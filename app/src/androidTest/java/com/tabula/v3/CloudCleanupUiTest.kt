package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.util.Log
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.app.UiAutomation
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.util.DebugAlbumLoadGate
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.CopyEvidenceStore
import com.tabula.v3.data.repository.FileOperationManager
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.SystemAlbumSyncManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.UUID

/** Real UI and MediaStore only. Opt in on a disposable emulator. */
@RunWith(AndroidJUnit4::class)
class CloudCleanupUiTest {
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = ins.targetContext
    private val fixtures get() = CloudFixtureCleanup(ctx, ins)
    private val photos = mutableListOf<CloudFixtureCleanup.Fixture>()
    private val sources = mutableSetOf<String>()
    private val albums get() = AlbumManager.getInstance(ctx)
    private var activity: android.app.Activity? = null
    private var probeAllowed = false
    private val albumName = "CloudProbe" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val metadataAlbumsForCleanup = mutableListOf<String>()

    private fun shell(command: String): String = ins.uiAutomation.executeShellCommand(command).use { p ->
        FileInputStream(p.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }
    @Before fun setup() = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
        probeAllowed = true
        shell("pm grant ${ctx.packageName} ${Manifest.permission.READ_MEDIA_IMAGES}")
        assertEquals(PackageManager.PERMISSION_GRANTED, ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES))
        AppPreferences(ctx).apply {
            hasCompletedOnboarding = true; hasAcknowledgedDisclaimer = true
            // 前序用例崩溃可能遗留慢加载接缝：每个用例前复位。
            debugAlbumLoadDelayMs = 0L
        }
        DebugAlbumLoadGate.reset()
        photo("Tabula/$albumName")
        albums.initialize()
        assertTrue("fixture bucket must be discovered", albums.albums.value.any { it.name == albumName && it.systemAlbumPath?.trimEnd('/') == "Pictures/Tabula/$albumName" })
        Unit
    }
    // Fixtures are created under the primary Pictures volume; use its item URI
    // when directly deleting our own synthetic media, matching the existing device probe.
    private fun primaryItem(uri: Uri): Uri = ContentUris.withAppendedId(
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentUris.parseId(uri)
    )
    private fun logMediaIdentity(uri: Uri, stage: String) {
        val owner = try {
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else "missing"
            } ?: "query-null"
        } catch (e: Exception) { "query-error:${e.javaClass.simpleName}:${e.message}" }
        Log.i("CloudMediaIdentity", "stage=$stage package=${ctx.packageName} opPackage=${ctx.opPackageName} uid=${android.os.Process.myUid()} uri=$uri owner=$owner")
    }
    // U18 诊断（run 42369922277 工件）：pm clear 后本进程首个 MediaStore 插入存在
    // provider 调用方身份解析竞态——行被创建但归属为空（logcat 证据：SQLiteQueryBuilder
    // "owner_package_name IN ()"、owner=query-null），创建者写自己的 pending 行即被
    // RecoverableSecurityException 拒绝（media/26），约 130ms 后身份解析完成，重试
    // 插入成功（media/28 owner=本应用）。创建者对自己的 pending 行必有写权限，失败即
    // 归属竞态而非产品缺陷；与 archive() 的 publish 0 行重试同口径做有界重试（保留
    // 竞态行供 @After shell 清理），仍失败则如实抛出。
    private fun photo(path: String = "CloudSafetyFixtures", register: Boolean = true): Uri {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            try {
                return insertPendingJpeg(path, register)
            } catch (e: Throwable) {
                lastError = e
                Log.w("CloudMediaIdentity", "fixture insert attempt=$attempt failed (provider identity race window)", e)
                if (attempt < 2) SystemClock.sleep(2000)
            }
        }
        throw requireNotNull(lastError)
    }

    private fun insertPendingJpeg(path: String, register: Boolean): Uri {
        val name = "cloud-" + UUID.randomUUID() + ".jpg"
        val item = requireNotNull(ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$path/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
        if (register) photos += fixtures.fixture(item)
        logMediaIdentity(item, "insert-pending")
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(name.hashCode() or -0x1000000)
            ctx.contentResolver.openOutputStream(item)!!.use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally { bitmap.recycle() }
        check(ctx.contentResolver.update(item, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        logMediaIdentity(item, "insert-published")
        return item
    }
    private suspend fun archive(source: Uri): Uri {
        sources += source.toString()
        // API37 偶发 publish 影响 0 行（run 40735652083，T01b 事务正确回滚）：
        // Failed/取消保留源，按 action 语义可安全重试一次。
        var outcome = albums.commitPendingArchive(
            albums.queueImageToAlbum(ContentUris.parseId(source), source.toString(), albumName, albumName).id
        )
        var retries = 0
        while (outcome != AlbumManager.ArchiveCommitOutcome.COMMITTED && retries < 2) {
            // publish 0 行在部分模拟器会话内连续出现：等待 MediaStore 稳定后有界重试。
            SystemClock.sleep(2000)
            outcome = albums.commitPendingArchive(
                albums.queueImageToAlbum(ContentUris.parseId(source), source.toString(), albumName, albumName).id
            )
            retries++
        }
        assertEquals(AlbumManager.ArchiveCommitOutcome.COMMITTED, outcome)
        val destination = Uri.parse(requireNotNull(CopyEvidenceStore(ctx).get(source.toString())).destinationUri)
        photos += fixtures.fixture(destination)
        logMediaIdentity(destination, "archive-copy")
        return destination
    }
    private fun present(uri: Uri): Boolean = requireNotNull(
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
    ) { "MediaStore query returned null: $uri" }.use { it.moveToFirst() }
    private fun displayNameOf(uri: Uri): String = requireNotNull(
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
    ) { "MediaStore query returned null: $uri" }.use {
        check(it.moveToFirst()) { "No row for $uri" }
        it.getString(0)
    }
    private fun captureUiFailure(label: String) {
        fun dump(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 30) return
            val r = Rect(); node.getBoundsInScreen(r)
            Log.e("CloudUiFailure", "${" ".repeat(depth)}pkg=${node.packageName} text=${node.text} desc=${node.contentDescription} bounds=$r clickable=${node.isClickable}")
            for (i in 0 until node.childCount) dump(node.getChild(i), depth + 1)
        }
        try {
            Log.e("CloudUiFailure", "Timed out waiting for: $label")
            Log.e("CloudUiFailure", "active root")
            dump(ins.uiAutomation.rootInActiveWindow, 0)
            ins.uiAutomation.windows.forEach { window ->
                Log.e("CloudUiFailure", "window type=${window.type} active=${window.isActive} focused=${window.isFocused}")
                dump(window.root, 0)
            }
            val dir = requireNotNull(ctx.getExternalFilesDir(null)).resolve("cloud-ui-failures")
            check(dir.mkdirs() || dir.isDirectory)
            ins.uiAutomation.takeScreenshot()?.let { bitmap ->
                try { dir.resolve("${UUID.randomUUID()}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }
        } catch (e: Exception) { Log.e("CloudUiFailure", "Could not capture UI evidence", e) }
    }
    private fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && (node.text?.toString()?.contains(label) == true || node.contentDescription?.toString()?.contains(label) == true)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), label)?.let { return it }
        return null
    }
    private fun waitFor(label: String, timeout: Long = 20000): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) {
            find(ins.uiAutomation.rootInActiveWindow, label)?.let { return it }
            SystemClock.sleep(100)
        }
        captureUiFailure(label)
        error("UI element not found: $label")
    }
    private fun tapNode(node: AccessibilityNodeInfo, label: String) {
        val bounds = Rect(); node.getBoundsInScreen(bounds)
        check(!bounds.isEmpty) { "Empty bounds for $label" }
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
    }
    private fun tap(label: String) = tapNode(waitFor(label), label)
    // 预测性返回动画期间背景层（图库）已组合：waitFor 会立即命中。
    // 返回后必须等详情真正关闭（"返回"消失）再点按，否则点按落在过渡层被吞。
    private fun waitUntilGone(label: String, timeout: Long = 10000) {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) {
            if (find(ins.uiAutomation.rootInActiveWindow, label) == null) return
            SystemClock.sleep(100)
        }
        captureUiFailure("still visible: $label")
        error("UI element still present: $label")
    }

    private fun withDetailGallery(block: () -> Unit) {
        photo()
        ActivityScenario.launch(MainActivity::class.java).use {
            clickDetailLabel("图库")
            awaitDetail("gallery is open") { nodes -> nodes.any { exactLabel(it, "新建图集") } }
            block()
        }
    }

    private fun openDetailAlbum(name: String) {
        var previousBounds: Rect? = null
        var lastScroll = SystemClock.uptimeMillis()
        var lastClick = lastScroll - 1000
        var sawDetail = false
        val attempts = mutableListOf<String>()
        awaitDetail("open detail title for $name", diagnostics = { "sawDetail=$sawDetail, clicks=$attempts" }) { nodes ->
            val detailVisible = nodes.any { exactLabel(it, "返回") }
            val galleryVisible = nodes.any { exactLabel(it, "新建图集") }
            sawDetail = sawDetail || detailVisible
            if (sawDetail || !galleryVisible) {
                // During the transition both pages can be present. Stop sending input
                // as soon as the detail is seen, even if it has the wrong title.
                previousBounds = null
                if (detailVisible && !galleryVisible && nodes.any { exactLabel(it, name) }) {
                    Log.i("CloudDetailNavigation", "Opened $name after ${attempts.size} clicks")
                    return@awaitDetail true
                }
                return@awaitDetail false
            }

            val node = detailClickTarget(nodes, name)
            val bounds = node?.let { Rect().also(it::getBoundsInScreen) }
            val stable = bounds != null && !bounds.isEmpty && bounds == previousBounds
            previousBounds = bounds
            val now = SystemClock.uptimeMillis()
            if (node != null && stable && attempts.size < 3 && now - lastClick >= 1000) {
                val accepted = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val attempt = "attempt=${attempts.size + 1} bounds=$bounds accepted=$accepted"
                attempts.add(attempt)
                Log.i("CloudDetailNavigation", "$name $attempt")
                lastClick = now
                previousBounds = null
            } else if (node == null && now - lastClick >= 1000 && now - lastScroll >= 600) {
                lastScroll = now
                nodes.firstOrNull {
                    it.isScrollable && it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            false
        }
    }

    private fun waitForDetailAlbum(name: String) {
        awaitDetail("detail title for $name") { nodes ->
            nodes.any { exactLabel(it, "返回") } && nodes.any { exactLabel(it, name) }
        }
    }

    private fun clickDetailLabel(label: String) {
        var target: AccessibilityNodeInfo? = null
        var previousBounds: Rect? = null
        awaitDetail("stable clickable label $label") { nodes ->
            target = detailClickTarget(nodes, label)
            val bounds = target?.let { node -> Rect().also(node::getBoundsInScreen) }
            val stable = bounds != null && !bounds.isEmpty && bounds == previousBounds
            previousBounds = bounds
            stable
        }
        val node = requireNotNull(target)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "Accessibility action was refused for $label at $previousBounds"
        }
    }

    private fun detailClickTarget(nodes: List<AccessibilityNodeInfo>, label: String): AccessibilityNodeInfo? {
        val candidates = nodes.asSequence().filter { exactLabel(it, label) }
            .mapNotNull { node ->
                generateSequence(node) { it.parent }
                    .firstOrNull { it.isVisibleToUser && it.isEnabled && it.isClickable }
            }.distinct().toList()
        check(candidates.size <= 1) { "Ambiguous clickable label $label" }
        return candidates.singleOrNull()
    }

    private fun exactLabel(node: AccessibilityNodeInfo, label: String): Boolean =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun awaitDetail(
        description: String,
        diagnostics: () -> String = { "" },
        predicate: (List<AccessibilityNodeInfo>) -> Boolean
    ) {
        val deadline = SystemClock.uptimeMillis() + 20000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = ins.uiAutomation.rootInActiveWindow
            if (root?.packageName?.toString() == ctx.packageName) {
                val nodes = buildList {
                    fun collect(node: AccessibilityNodeInfo?) {
                        if (node == null) return
                        if (node.isVisibleToUser) add(node)
                        for (i in 0 until node.childCount) collect(node.getChild(i))
                    }
                    collect(root)
                }
                if (predicate(nodes)) return
            }
            SystemClock.sleep(100)
        }
        val failure = "$description ${diagnostics()}".trim()
        captureUiFailure(failure)
        error("Timed out waiting for $failure")
    }
    private fun startAndOpenDialog() {
        activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        tap("图库")
        val end = SystemClock.uptimeMillis() + 20000
        var ready = false
        var tapCount = 0
        var lastTap = 0L
        while (SystemClock.uptimeMillis() < end) {
            val root = ins.uiAutomation.rootInActiveWindow
            if (find(root, "删除原位置的照片") != null) { ready = true; break }
            // API36 观察到单次点按后对话框偶发未出现（run 40723464281）：
            // 有界重试点按（最多 3 次、间隔 4 秒），对话框出现即停。
            if (tapCount < 3 && SystemClock.uptimeMillis() - lastTap > 4000) {
                find(root, "清理原图")?.let { tapNode(it, "清理原图"); tapCount++; lastTap = SystemClock.uptimeMillis() }
            }
            SystemClock.sleep(100)
        }
        if (!ready) { captureUiFailure("删除原位置的照片 or 清理原图"); error("Neither cleanup dialog nor button appeared") }
        waitFor("删除原位置的照片")
        waitFor("检测到有 1 张照片")
    }
    private fun awaitCondition(description: String, predicate: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 20000
        while (SystemClock.uptimeMillis() < end) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error("Timed out: $description")
    }

    private fun requestSingleSourceDeletion(source: Uri): Int {
        check(photos.any { it.uri == source } && present(source))
        waitFor("删除原位置的照片")
        waitFor("检测到有 1 张照片")
        val root = requireNotNull(ins.uiAutomation.rootInActiveWindow)
        check(root.packageName?.toString() == ctx.packageName)
        tap("删除原图")
        return root.windowId
    }

    private fun awaitSingleSourceDeletion(
        appDialogId: Int, description: String, predicate: () -> Boolean
    ) {
        val officialPackages = setOf(
            "com.android.providers.media", "com.android.providers.media.module",
            "com.google.android.providers.media.module"
        )
        val affirmatives = setOf("Allow", "Delete", "允许", "删除")
        val singular = listOf(
            "this photo", "this image", "this item", "this file", "这张照片", "这张图片", "此照片"
        )
        val oneItem = Regex("""(?<!\d)1\s*(?:photos?\b|images?\b|items?\b|files?\b|张照片|张图片)""", RegexOption.IGNORE_CASE)
        val appLabel = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
        val deadline = SystemClock.uptimeMillis() + 20_000
        var permissionWindow: Int? = null
        var lastClick = -1_000L
        var attempts = 0
        var accepted = false
        var previousBounds: Rect? = null
        var diagnostics = "no media confirmation window"
        while (SystemClock.uptimeMillis() < deadline && !Thread.currentThread().isInterrupted) {
            if (predicate()) return
            val root = ins.uiAutomation.rootInActiveWindow
            val owner = root?.packageName?.toString()
            if (!accepted && root != null && owner != null && owner in officialPackages && root.windowId != appDialogId &&
                (permissionWindow == null || permissionWindow == root.windowId)
            ) {
                val visible = buildList {
                    fun collect(node: AccessibilityNodeInfo?) {
                        if (node == null) return
                        if (node.isVisibleToUser && node.packageName?.toString() == owner) add(node)
                        for (i in 0 until node.childCount) collect(node.getChild(i))
                    }
                    collect(root)
                }
                val text = visible.filterNot { it.isClickable }
                    .mapNotNull { (it.text ?: it.contentDescription)?.toString() }.joinToString(" ")
                val matchesApp = appLabel.isNotBlank() && text.contains(appLabel)
                val deleteRequest = text.contains("delete", ignoreCase = true) || text.contains("删除")
                val singleItem = oneItem.containsMatchIn(text) || singular.any { text.contains(it, ignoreCase = true) }
                val buttons = visible.filter { node ->
                    node.isEnabled && node.isClickable &&
                        affirmatives.any { it.equals(node.text?.toString()?.trim(), ignoreCase = true) }
                }
                diagnostics = "owner=$owner expectedApp=$matchesApp delete=$deleteRequest singleItem=$singleItem " +
                    "affirmativeButtons=${buttons.size} attempts=$attempts"
                val button = buttons.singleOrNull()?.takeIf { matchesApp && deleteRequest && singleItem }
                val bounds = button?.let { Rect().also(it::getBoundsInScreen) }
                if (button != null && bounds != null && !bounds.isEmpty && bounds == previousBounds &&
                    attempts < 3 && SystemClock.uptimeMillis() - lastClick >= 1_000
                ) {
                    permissionWindow = root.windowId
                    attempts++
                    lastClick = SystemClock.uptimeMillis()
                    accepted = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i("CloudDeleteConfirm", "$owner attempt=$attempts accepted=$accepted")
                }
                previousBounds = bounds
            } else {
                previousBounds = null
            }
            SystemClock.sleep(100)
        }
        error("Timed out: $description ($diagnostics, accepted=$accepted)")
    }
    @Test fun laterCandidateIsNotDeleted() = runBlocking {
        val first = photo(); archive(first)
        val later = photo()
        startAndOpenDialog()
        archive(later)
        assertTrue("confirmed source starts in source records", first in albums.getAllSourceImages())
        assertTrue("new source starts in source records", later in albums.getAllSourceImages())
        val permission = requestSingleSourceDeletion(first)
        awaitSingleSourceDeletion(permission, "deletion callback persisted source record cleanup") {
            first !in albums.getAllSourceImages()
        }
        assertFalse("confirmed source must be deleted", present(first))
        assertTrue("new candidate must remain", present(later))
        assertTrue("new candidate must remain eligible for later confirmation", later in albums.getAllSourceImages())
    }
    @Test fun albumDetailLoadFailureShowsBannerAndRetryRecovers() = runBlocking {
        // C0-DETAIL-EMPTY-RETRY（非空相册路径）：详情加载失败 → 错误横幅+重试可见；
        // 解除注入后重试成功，真实图片出现、横幅消失。
        // 注：空相册（imageCount==0）分支由下方
        // albumDetailEmptyAlbumLoadFailureShowsErrorAndRetryShowsRealImage 专门覆盖。
        val name = photos.single { it.path == "Pictures/Tabula/$albumName/" }.name
        val preferences = AppPreferences(ctx)
        withDetailGallery {
            preferences.debugForceAlbumLoadFailure = true
            try {
                openDetailAlbum(albumName)
                waitFor("图集加载失败，当前显示为上次结果")
                waitFor("重试")
            } finally {
                preferences.debugForceAlbumLoadFailure = false
            }
            clickDetailLabel("重试")
            waitFor(name)
            waitForDetailAlbum(albumName)
            waitUntilGone("图集加载失败")
            waitUntilGone("重试")
        }
    }

    @Test fun albumDetailEmptyAlbumLoadFailureShowsErrorAndRetryShowsRealImage() = runBlocking {
        // C0-DETAIL-EMPTY-RETRY（空相册分支）：元数据空图集首次详情加载失败 →
        // 空态错误行+重试可见；解除注入并放入真实照片后重试，真实图片出现、错误消失。
        // 空图集不经 createAlbum 构造（O2：API37 scoped storage createBucket 失败）：
        // refreshAlbumsFromSystem 会把仅存在于元数据的图集恢复为 imageCount=0 的空图集，
        // 与 createAlbum 成功后的持久化形态一致（仅元数据、无系统 bucket）。
        val emptyAlbumName = "CloudEmpty" + UUID.randomUUID().toString().replace("-", "").take(10)
        metadataAlbumsForCleanup += emptyAlbumName
        albums.updateAlbum(Album(id = emptyAlbumName, name = emptyAlbumName))
        assertTrue(
            "metadata-only album must surface as empty album",
            albums.albums.value.any { it.name == emptyAlbumName && it.imageCount == 0 }
        )
        val preferences = AppPreferences(ctx)
        withDetailGallery {
            preferences.debugForceAlbumLoadFailure = true
            try {
                openDetailAlbum(emptyAlbumName)
                waitFor("图集加载失败，未能获取照片")
                waitFor("重试")
            } finally {
                preferences.debugForceAlbumLoadFailure = false
            }
            val retryPhoto = photo("Tabula/$emptyAlbumName")
            val photoName = displayNameOf(retryPhoto)
            clickDetailLabel("重试")
            waitFor(photoName)
            waitForDetailAlbum(emptyAlbumName)
            assertNull("empty-state error row must be gone after retry",
                find(ins.uiAutomation.rootInActiveWindow, "图集加载失败，未能获取照片"))
        }
    }

    @Test fun albumDetailSlowLoadSwitchShowsNewAlbumContentAndCancelIsSafe() = runBlocking {
        // C0/T05 切图集/取消：debug 接缝在详情查询完成后延迟返回，制造可控慢加载窗口。
        // 1) 加载中返回：不崩溃、图库可达（取消的加载不得污染导航栈或相册状态）；
        // 2) 重开相册：慢加载完成后真实照片出现（被取消的首查不影响重试）；
        // 3) 切到另一图集：新页只显示新图集内容，旧图集照片不覆盖新页面。
        val switchAlbumName = "CloudSwitch" + UUID.randomUUID().toString().replace("-", "").take(10)
        metadataAlbumsForCleanup += switchAlbumName
        albums.updateAlbum(Album(id = switchAlbumName, name = switchAlbumName))
        val switchPhoto = photo("Tabula/$switchAlbumName")
        val switchPhotoName = displayNameOf(switchPhoto)
        val basePhoto = photo("Tabula/$albumName")
        val basePhotoName = displayNameOf(basePhoto)
        AppPreferences(ctx).debugAlbumLoadDelayMs = 4000L
        try {
            withDetailGallery {
                openDetailAlbum(albumName)
                // Return during the guarded slow load, then reopen in this same activity.
                SystemClock.sleep(1500)
                shell("input keyevent 4")
                waitUntilGone("返回")
                openDetailAlbum(albumName)
                waitFor(basePhotoName, timeout = 20000)
                shell("input keyevent 4")
                waitUntilGone("返回")
                openDetailAlbum(switchAlbumName)
                waitFor(switchPhotoName, timeout = 20000)
                assertNull("previous album photo must not leak into the switched page",
                    find(ins.uiAutomation.rootInActiveWindow, basePhotoName))
            }
        } finally {
            AppPreferences(ctx).debugAlbumLoadDelayMs = 0L
        }
    }

    @Test fun albumDetailLateResultAfterSwitchDoesNotOverwriteNewPage(): Unit = runBlocking {
        val switchAlbumName = "CloudLate" + UUID.randomUUID().toString().replace("-", "").take(10)
        metadataAlbumsForCleanup += switchAlbumName
        albums.updateAlbum(Album(id = switchAlbumName, name = switchAlbumName))
        val switchPhotoName = displayNameOf(photo("Tabula/$switchAlbumName"))
        val basePhotoName = displayNameOf(photo("Tabula/$albumName"))
        val baseAlbum = albums.albums.value.single { it.name == albumName }
        val request = DebugAlbumLoadGate.arm(baseAlbum.id)
        try {
            withDetailGallery {
                try {
                    openDetailAlbum(albumName)
                    awaitCondition("old album request entered: ${request.albumId}") { request.entered }
                    assertFalse("old request must stay blocked until explicitly released", request.completed)
                    shell("input keyevent 4")
                    waitUntilGone("返回")
                    openDetailAlbum(switchAlbumName)
                    waitFor(switchPhotoName)
                    assertFalse("new page must render before old request completes", request.completed)
                    request.release()
                    awaitCondition("old album request completed after release") { request.completed }
                    ins.waitForIdleSync()
                    assertNull("late previous-album result must not leak into the new page",
                        find(ins.uiAutomation.rootInActiveWindow, basePhotoName))
                    waitFor(switchPhotoName)
                    waitForDetailAlbum(switchAlbumName)
                } finally {
                    // Release before ActivityScenario closes, even if an assertion fails.
                    request.release()
                }
            }
        } finally {
            request.release()
            DebugAlbumLoadGate.reset()
        }
    }

    @Test fun archiveFailureShowsToastAndKeepsSource() = runBlocking {
        val source = photo()
        val protection = photo()
        val fixtureIds = setOf(ContentUris.parseId(source), ContentUris.parseId(protection))
        val fixtureNames = listOf(displayNameOf(source), displayNameOf(protection))
        val target = albums.albums.value.single { it.name == albumName }
        val beforeImages = albums.getAlbumDetailImages(target.id).map { it.uri }.toSet()
        val beforeSources = albums.getAllSourceImages().toSet()
        val evidence = CopyEvidenceStore(ctx)
        val beforeEvidence = evidence.loadAll()
        val failureTitle = "未能确认归档成功 · $albumName"
        val preferences = AppPreferences(ctx)
        val previousMode = preferences.tagSelectionMode
        preferences.tagSelectionMode = TagSelectionMode.LIST_POPUP
        SystemAlbumSyncManager.debugForceArchiveCopyFailure = true
        var selectedSource: Uri? = null
        try {
            activity = ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // The enabled share button proves a current card exists. The top-bar
            // "选择图集" button opens cleanup mode, not the archive picker.
            val share = waitFor("分享当前照片")
            assertTrue("current card must be available", share.isEnabled)
            waitFor("↓ 下滑选择图集")
            var card: AccessibilityNodeInfo? = null
            awaitCondition("synthetic photo card is rendered") {
                card = fixtureNames.firstNotNullOfOrNull { find(ins.uiAutomation.rootInActiveWindow, it) }
                card != null
            }
            val bounds = Rect()
            requireNotNull(card).getBoundsInScreen(bounds)
            assertTrue("rendered photo card must have usable geometry", bounds.width() > 0 && bounds.height() > 0)
            val x = bounds.centerX()
            shell("input swipe $x ${bounds.top + bounds.height() / 3} $x ${bounds.top + bounds.height() * 5 / 6} 700")
            waitFor("选择相册")
            val completed = ins.uiAutomation.executeAndWaitForEvent(
                {
                    tap(albumName)
                    awaitCondition("UI selection queued the fixture for archive") {
                        albums.getLastPendingArchive()?.let { action ->
                            assertEquals("real picker must select the target album", target.id, action.albumId)
                            assertTrue("real current card must be one of this test's synthetic sources", action.imageId in fixtureIds)
                            selectedSource = Uri.parse(action.imageUri)
                            assertEquals("queued URI must identify the same synthetic image", action.imageId, ContentUris.parseId(selectedSource!!))
                            true
                        } ?: false
                    }
                },
                UiAutomation.AccessibilityEventFilter { event ->
                    event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.packageName?.toString() == ctx.packageName &&
                        event.text.any { it.toString() == failureTitle }
                }, 30000
            )
            completed.recycle()
            val classifiedSource = requireNotNull(selectedSource)
            assertNull("failed commit must clear its pending action", albums.getLastPendingArchive())
            assertTrue("the actual classified source must remain", present(classifiedSource))
            assertTrue("other synthetic source must remain", present(source) && present(protection))
            assertEquals("copy failure must not add a source ledger record", beforeSources, albums.getAllSourceImages().toSet())
            assertNull("copy failure must not persist copy evidence", evidence.get(classifiedSource.toString()))
            assertEquals("copy failure must not change the copy evidence ledger", beforeEvidence, evidence.loadAll())
            assertEquals("copy failure must not create a target copy", beforeImages,
                albums.getAlbumDetailImages(target.id).map { it.uri }.toSet())
            val history = OrganizerHistory.read(ctx).single { it.title == failureTitle }
            assertTrue("history must identify the classified source",
                history.detail.lineSequence().first() in
                    setOf(displayNameOf(classifiedSource), ContentUris.parseId(classifiedSource).toString()))
            assertEquals("history must record original retention", "原图已保留", history.detail.lineSequence().last())
        } finally {
            SystemAlbumSyncManager.debugForceArchiveCopyFailure = false
            preferences.tagSelectionMode = previousMode
            albums.cancelLastPendingArchive()
        }
    }

    @Test fun unknownDeleteVerificationKeepsSourceRecordAndReportsReason() = runBlocking {
        val source = photo(); archive(source)
        startAndOpenDialog()
        assertTrue(source in albums.getAllSourceImages())
        FileOperationManager.debugForceUnknownUris = setOf(source.toString())
        val permissionFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        var permissionThread: Thread? = null
        try {
            val event = ins.uiAutomation.executeAndWaitForEvent(
                {
                    val permission = requestSingleSourceDeletion(source)
                    permissionThread = Thread {
                        try { awaitSingleSourceDeletion(permission, "physical source deletion") { !present(source) } }
                        catch (e: Throwable) { permissionFailure.set(e) }
                    }.also { it.start() }
                },
                UiAutomation.AccessibilityEventFilter { event ->
                    event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.packageName?.toString() == ctx.packageName &&
                        event.text.any { text -> text.toString().contains("尚未确认删除") &&
                            text.toString().contains("无法确认删除结果") }
                }, 30000
            )
            event.recycle()
            val worker = requireNotNull(permissionThread)
            worker.join(25000)
            assertFalse("permission handling must finish", worker.isAlive)
            permissionFailure.get()?.let { throw AssertionError("system delete did not finish", it) }
            // The real system delete occurred. UNKNOWN is injected only into the subsequent
            // verification; retaining the record is conservative, not evidence the file exists.
            assertFalse("system actually deleted the fixture", present(source))
            assertTrue("unknown source record must remain for later reconciliation", source in albums.getAllSourceImages())
        } finally {
            FileOperationManager.debugForceUnknownUris = emptySet()
            permissionThread?.let { it.interrupt(); it.join(25000) }
        }
    }

    @Test fun invalidatedCopyKeepsConfirmedOriginal() = runBlocking {
        val source = photo(); val destination = archive(source)
        startAndOpenDialog()
        assertEquals(1, ctx.contentResolver.delete(primaryItem(destination), null, null))
        assertFalse("injected copy deletion must take effect", present(destination))
        // API37（run 42840727007 工件）：确认点按落在 AlertDialog 入场动画窗口内被丢弃——
        // logcat 证据：对话框 back-callback 注册后 20s 未清空、无点击事件、系统侧全程无
        // Toast 窗口（VRI-Toast），等待期唯一的 a11y 事件是对话框自身的入场
        // TYPE_WINDOW_STATE_CHANGED（EventTime 147108≈开窗后 190ms）。即 onConfirm 从未
        // 执行、生产 Toast 从未入队：操作未完成（点按丢失），非反馈缺失/非观测失效。
        // 与 startAndOpenDialog 对"清理原图"的有界重点同口径修夹具：监听先于命令生效
        // （超时报告能捕获入场事件为证），命令内点按后验证对话框确实关闭，仍开着则
        // 重点按；有界重试耗尽仍开着则如实失败，不改断言语义。
        val completed = ins.uiAutomation.executeAndWaitForEvent(
            {
                var taps = 0
                var lastTap = 0L
                val deadline = SystemClock.uptimeMillis() + 10000
                while (SystemClock.uptimeMillis() < deadline) {
                    val confirm = find(ins.uiAutomation.rootInActiveWindow, "删除原图")
                    if (confirm == null && ins.uiAutomation.rootInActiveWindow != null) {
                        return@executeAndWaitForEvent // 对话框已关闭，Toast 事件由外层监听捕获
                    }
                    if (confirm != null && taps < 5 && SystemClock.uptimeMillis() - lastTap > 1500) {
                        tapNode(confirm, "删除原图")
                        taps++
                        lastTap = SystemClock.uptimeMillis()
                    }
                    SystemClock.sleep(100)
                }
                throw IllegalStateException(
                    "delete-original dialog never accepted the confirm tap after $taps bounded retaps"
                )
            },
            UiAutomation.AccessibilityEventFilter { event ->
                event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    event.text.any { it.toString().contains("副本尚未验证，已保留 1 张原图") }
            }, 20000
        )
        completed.recycle()
        assertTrue("unverified source must remain", present(source))
    }
    @After fun cleanup() = runBlocking {
        if (!probeAllowed) return@runBlocking
        val errors = mutableListOf<Throwable>()
        fun attempt(block: () -> Unit) { try { block() } catch (e: Throwable) { errors += e } }
        activity?.let { current ->
            ins.runOnMainSync { current.finish() }
            ins.waitForIdleSync()
            awaitCondition("activity destruction") { current.isDestroyed }
        }
        try { albums.clearDeletedUris(sources) } catch (e: Throwable) { errors += e }
        metadataAlbumsForCleanup.forEach { name ->
            try { albums.deleteAlbum(name) } catch (e: Throwable) { errors += e }
        }
        var sentinel: CloudFixtureCleanup.Fixture? = null
        attempt { sentinel = fixtures.fixture(photo("CloudSafetySentinel", register = false)) }
        photos.forEach { f -> attempt { fixtures.removeFixture(f) } }
        sentinel?.let { f ->
            attempt { check(fixtures.queryFixture(f) && present(f.uri)) { "Unrelated sentinel was removed" } }
            attempt { fixtures.removeFixture(f) }
        }
        if (errors.isNotEmpty()) {
            val failure = AssertionError("Fixture cleanup failed (${errors.size} errors)")
            errors.forEach { failure.addSuppressed(it) }
            throw failure
        }
    }
}
