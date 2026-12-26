package com.tabula.v3

import android.Manifest
import android.content.ContentValues
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.CopyEvidenceStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Test
import java.io.File
import java.util.UUID

/** Real gallery, editor and archive gesture, restricted to the empty dedicated Day35 candidate. */
class AlbumDisplayEditDeviceTest : ViewerGlassDeviceFixture() {
    private val token = UUID.randomUUID().toString().replace("-", "").take(10)
    private val original = "Physical$token"
    private val alias = "Display$token"
    private val location = "Pictures/AlbumEdit$token/$original/"
    private val sourceLocation = "Pictures/AlbumEdit$token/Source/"
    private val targetDisplayName = "target-$token.jpg"
    private val sourceDisplayName = "source-$token.jpg"
    private val resolver = ctx.contentResolver
    private val fixtures = CloudFixtureCleanup(ctx, ins)
    private val owned = mutableListOf<CloudFixtureCleanup.Fixture>()
    private val manager get() = AlbumManager.getInstance(ctx)
    private val metadata get() = File(ctx.filesDir, "albums_metadata.json")

    @Test
    fun editingDisplayNameSurvivesRestartAndArchiveUsesOriginalPhysicalAlbum() {
        guard()
        val seedHistory = ctx.getSharedPreferences("organizer_history", 0)
        val originalEvents = seedHistory.getString("events", null)
        val onboarding = prefs.hasCompletedOnboarding
        val disclaimer = prefs.hasAcknowledgedDisclaimer
        val tagMode = prefs.tagSelectionMode
        val swipeStyle = prefs.swipeStyle
        val mode = prefs.recommendMode
        val pinned = prefs.pinnedAlbumNames.toSet()
        var source: CloudFixtureCleanup.Fixture? = null
        var sourceBytes: ByteArray? = null
        var failure: Throwable? = null
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.swipeStyle = SwipeStyle.DRAW
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            prefs.pinAlbum(original)
            val target = insert(targetDisplayName, location, 0xff2457ad.toInt())
            val createdSource = insert(sourceDisplayName, sourceLocation, 0xffc06522.toInt())
            source = createdSource
            val expectedSource = bytes(createdSource.uri).also { sourceBytes = it }
            val expectedTarget = bytes(target.uri)
            // The album is a real system bucket. Keep its seed out of Deck recommendations
            // so only the owned source can reach the archive gesture.
            runBlocking { manager.setAlbumExcludedFromRecommend(original, true) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity = it }
                openGallery()
                openAlbum(original)
                waitDetail(original, target.name)
                click("更多")
                click("编辑相册")
                await("display-name editor explains its scope") {
                    visible("修改显示名称") && visible("仅在 Tabula 中显示，系统文件夹不会改名")
                }
                await("editing starts with the original name") { editable()?.text?.toString() == original }
                setEditable(alias)
                click("确认")
                waitDetail(alias, target.name)
                check(!visible("修改显示名称"))
                backToGallery()
                await("gallery displays only the new label for the edited album", diagnostics = {
                    "cards=" + appNodes().mapNotNull { it.text }.take(30) +
                        " manager=" + manager.albums.value.map { it.id to it.displayName }
                }) { visible(alias) && !visible(original) }
                assertPhysicalAlbum(target, expectedTarget)
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity = it }
                openGallery()
                await("gallery after activity restart shows persisted alias") { visible(alias) && !visible(original) }
                openAlbum(alias)
                waitDetail(alias, target.name)
                backToGallery()
                click("卡片")
                await("the dedicated source is the only actionable Deck photo") {
                    visible("分享当前照片") && visible(createdSource.name) && !visible("新建图集")
                }
                val screen = displayBounds()
                swipe(screen.centerX(), screen.top + screen.height() * 30 / 100,
                    screen.centerX(), screen.top + screen.height() * 86 / 100)
                await("archive sheet") { visible("选择相册") && visible("搜索相册") }
                click("搜索相册")
                setEditable("no-match-$token")
                await("search is active and excludes the target") { visible("没有匹配的相册") && archiveTarget() == null }
                setEditable(original)
                await("physical name search resolves the displayed alias and original path") { archiveTarget() != null }
                setEditable("no-match-$token")
                await("changing queries removes the target again") { visible("没有匹配的相册") && archiveTarget() == null }
                setEditable(alias)
                await("display name search resolves the same path") { archiveTarget() != null }
                val row = requireNotNull(archiveTarget())
                check(row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Archive target refused its accessibility action" }
                await("pending archive targets the same physical album", timeoutMs = 2_500) {
                    manager.getLastPendingArchive()?.let { action ->
                        check(action.imageUri == createdSource.uri.toString() &&
                            action.imageId == createdSource.id && action.albumId == original && action.albumName == original)
                        val targetLocation = requireNotNull(action.copyTarget)
                        check(!targetLocation.ambiguous && targetLocation.volumeName == target.volume &&
                            targetLocation.relativePath?.trimEnd('/') == location.trimEnd('/'))
                        true
                    } ?: false
                }
                val store = CopyEvidenceStore(ctx)
                var destination: Uri? = null
                await("archive publishes copy evidence for the same source") {
                    destination = runBlocking { store.get(createdSource.uri.toString()) }?.destinationUri?.let(Uri::parse)
                    destination != null
                }
                val copy = fixtures.fixture(requireNotNull(destination))
                check(copy.path == location && copy.volume == target.volume)
                check(bytes(copy.uri).contentEquals(expectedSource)) { "Archive copy has different bytes" }
                check(copy.id != target.id && copy.id != createdSource.id)
                check(bytes(createdSource.uri).contentEquals(expectedSource))
                assertPhysicalAlbum(target, expectedTarget)
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            val errors = mutableListOf<Throwable>()
            fun attempt(action: () -> Unit) {
                runCatching(action).exceptionOrNull()?.let(errors::add)
            }
            attempt { prefs.hasCompletedOnboarding = onboarding; prefs.hasAcknowledgedDisclaimer = disclaimer }
            attempt { prefs.tagSelectionMode = tagMode; prefs.swipeStyle = swipeStyle; prefs.recommendMode = mode; prefs.pinnedAlbumNames = pinned }
            source?.let { row ->
                attempt {
                    val content = sourceBytes
                    if (content != null) discoverOwnedCopies(row, content).forEach { copy ->
                        attempt { fixtures.removeFixture(copy) }
                    }
                }
                attempt { runBlocking { manager.clearDeletedUris(setOf(row.uri.toString())) } }
                attempt {
                    val raw = seedHistory.getString("events", null) ?: return@attempt
                    val old = JSONArray(raw)
                    val kept = JSONArray()
                    for (index in 0 until old.length()) {
                        val entry = old.getJSONObject(index)
                        val title = entry.optString("title").substringAfterLast(" · ")
                        val sourceLabel = entry.optString("detail").substringBefore('\n')
                        if (title !in setOf(original, alias) || sourceLabel !in setOf(row.name, row.id.toString())) {
                            kept.put(entry)
                        }
                    }
                    if (kept.length() != old.length()) {
                        val baseline = JSONArray(originalEvents ?: "[]")
                        val editor = seedHistory.edit()
                        if (kept.toString() == baseline.toString()) {
                            if (originalEvents == null) editor.remove("events")
                            else editor.putString("events", originalEvents)
                        } else editor.putString("events", kept.toString())
                        check(editor.commit())
                    }
                }
            }
            owned.forEach { row -> attempt { fixtures.removeFixture(row) } }
            for (name in listOf(original, alias)) {
                attempt { if (name in metadataNames()) runBlocking { manager.deleteAlbum(name) } }
                attempt { AlbumUsageTracker.getInstance(ctx).clearAlbumRecords(name) }
            }
            val originalFailure = failure
            if (originalFailure != null) errors.forEach(originalFailure::addSuppressed)
            else if (errors.isNotEmpty()) throw AssertionError("Synthetic edit fixture cleanup failed").apply {
                errors.forEach(::addSuppressed)
            }
        }
    }

    private fun assertPhysicalAlbum(target: CloudFixtureCleanup.Fixture, expected: ByteArray) {
        check(fixtures.fixture(target.uri) == target && bytes(target.uri).contentEquals(expected))
        check(alias !in metadataNames()) { "Display alias became a separate metadata record" }
        check(original in metadataNames()) { "The original album has no persisted metadata" }
        val names = manager.albums.value
        check(names.any { it.id == original && it.name == original && it.systemAlbumPath?.trimEnd('/') == location.trimEnd('/') })
        check(names.none { it.id == alias || it.name == alias })
        check(visibleRows().none { it.path.trimEnd('/').substringAfterLast('/') == alias }) { "A physical bucket was created for the alias" }
        val storage = Environment.getExternalStorageDirectory()
        check(!File(storage, "Pictures/Tabula/$alias").exists() && !File(storage, "Pictures/AlbumEdit$token/$alias").exists())
    }

    private fun metadataNames(): Set<String> {
        if (!metadata.exists()) return emptySet()
        val rows = JSONArray(metadata.readText())
        return (0 until rows.length()).mapTo(hashSetOf()) { rows.getJSONObject(it).getString("name") }
    }

    private fun discoverOwnedCopies(source: CloudFixtureCleanup.Fixture, content: ByteArray): List<CloudFixtureCleanup.Fixture> =
        visibleRows().filter { row ->
            row.id != source.id && row.name == source.name && row.volume == source.volume &&
                (row.path == location || row.path == "Pictures/Tabula/$alias/" || row.path == "Pictures/AlbumEdit$token/$alias/") &&
                bytes(row.uri).contentEquals(content)
        }

    private fun visibleRows(): List<CloudFixtureCleanup.Fixture> =
        requireNotNull(resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(M._ID, M.VOLUME_NAME, M.DISPLAY_NAME, M.RELATIVE_PATH), null, null, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val volume = cursor.getString(1)
                    val uri = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), id)
                    add(CloudFixtureCleanup.Fixture(uri, volume, id, cursor.getString(2), cursor.getString(3)))
                }
            }
        }

    private fun insert(name: String, path: String, color: Int): CloudFixtureCleanup.Fixture {
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(M.DISPLAY_NAME, name); put(M.MIME_TYPE, "image/jpeg")
                put(M.RELATIVE_PATH, path); put(M.IS_PENDING, 1)
            }))
        val row = fixtures.fixture(uri)
        check(row.name == name && row.path == path)
        owned.add(row)
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            requireNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply { put(M.IS_PENDING, 0) }, null, null) == 1)
        return row
    }

    private fun bytes(uri: Uri): ByteArray = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun openGallery() {
        click("图库")
        await("real gallery is open") { visible("新建图集") }
    }

    private fun backToGallery() {
        ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("returned to real gallery") { visible("新建图集") && !visible("返回") }
    }

    private fun openAlbum(name: String) {
        var nextClick = 0L
        var attempts = 0
        var sawDetail = false
        var previous: Rect? = null
        await("entered exact details for $name", diagnostics = { "attempts=$attempts sawDetail=$sawDetail" }) {
            sawDetail = sawDetail || visible("返回")
            if (sawDetail) return@await visible("返回") && !visible("新建图集") && visible(name)
            val node = clickable(name)?.takeIf { visible("新建图集") }
            val box = node?.let(::bounds)
            if (node != null && box != null && !box.isEmpty && box == previous &&
                attempts < 3 && SystemClock.uptimeMillis() >= nextClick
            ) {
                val accepted = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                attempts++
                Log.i("AlbumDisplayEdit", "open=$name attempts=$attempts bounds=$box accepted=$accepted")
                nextClick = SystemClock.uptimeMillis() + 1_000
                previous = null
            } else previous = box
            false
        }
    }

    private fun waitDetail(title: String, photo: String) {
        await("detail title $title and unchanged thumbnail") {
            visible("返回") && visible(title) && visible(photo) && !visible("新建图集")
        }
    }

    private fun editable(): AccessibilityNodeInfo? = appNodes().singleOrNull { it.isEditable && it.isEnabled }

    private fun setEditable(text: String) {
        var input: AccessibilityNodeInfo? = null
        await("editable field for $text") { editable().also { input = it } != null }
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        check(requireNotNull(input).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        await("field reads back $text") { editable()?.text?.toString() == text }
    }

    private fun archiveTarget(): AccessibilityNodeInfo? {
        val nodes = appNodes()
        val path = location.trimEnd('/')
        val locationNodes = nodes.filter {
            val value = text(it)
            value.contains(path) && value.contains("内部存储")
        }
        val candidates = locationNodes.mapNotNull(::clickableAncestor).distinct().filter { row ->
            nodes.any { it.text?.toString() == alias && generateSequence(it) { node -> node.parent }.any { it == row } } ||
                text(row).contains(alias)
        }
        return candidates.singleOrNull()
    }

    private fun appNodes(): List<AccessibilityNodeInfo> =
        nodes().filter { it.isVisibleToUser && it.packageName?.toString() == ctx.packageName }

    private fun text(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text, node.contentDescription).joinToString("\n")

    private fun visible(label: String): Boolean = appNodes().any { exact(it, label) }

    private fun exact(node: AccessibilityNodeInfo, label: String): Boolean =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled && it.isVisibleToUser }

    private fun clickable(label: String): AccessibilityNodeInfo? =
        appNodes().filter { exact(it, label) }.mapNotNull(::clickableAncestor).distinct().singleOrNull()

    private fun click(label: String) {
        var target: AccessibilityNodeInfo? = null
        await("unique clickable $label") { clickable(label).also { target = it } != null }
        check(requireNotNull(target).performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            "Accessibility click refused for $label"
        }
    }

    private fun guard() {
        check(InstrumentationRegistry.getArguments().getString("editAllow") == "emulator-synthetic")
        check(Build.VERSION.SDK_INT == 35 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(ctx.packageName == "com.tabula.v3.glass45.rc1" && ins.context.packageName == "${ctx.packageName}.test")
        check(ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu"))
            .bufferedReader().use { it.readText().trim() }
        check(qemu == "1")
        val query = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        requireNotNull(resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(M._ID), query, null))
            .use { check(!it.moveToFirst()) { "Dedicated empty AVD required" } }
        check(metadataNames().isEmpty()) { "Dedicated empty album metadata required" }
    }
}
