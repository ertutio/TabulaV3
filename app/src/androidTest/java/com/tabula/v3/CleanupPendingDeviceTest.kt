package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumCleanupEngine
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.UUID

class CleanupPendingDeviceTest : ViewerGlassDeviceFixture() {
    private enum class Operation { RECYCLE, ARCHIVE, MISSING_DESTINATION, DISPOSE }

    @Test fun recycleUndoThenCommit() = exercise(Operation.RECYCLE)
    @Test fun archiveUndoThenCommit() = exercise(Operation.ARCHIVE)
    @Test fun failedArchiveRetainsGroup() = exercise(Operation.MISSING_DESTINATION)
    @Test fun pendingWriteSurvivesDeckDisposal() = exercise(Operation.DISPOSE)

    private data class MediaRow(val uri: Uri, val albumPath: String, val name: String, val owner: String?)

    private fun exercise(operation: Operation) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "Use a dedicated emulator" }
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(mediaRows().isEmpty()) { "An empty image library is required" }
        check(prefs.currentCleanupAlbumId == null) { "Start outside dedicated cleanup" }

        val archive = operation == Operation.ARCHIVE || operation == Operation.MISSING_DESTINATION
        val engine = AlbumCleanupEngine.getInstance(ctx)
        val manager = AlbumManager.getInstance(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        check(runBlocking { bin.readRecycleBinForReview().isEmpty() && bin.pendingDeletionUris().isEmpty() })
        check(manager.getLastPendingArchive() == null)
        val originalHistory = runBlocking { OrganizerHistory.read(ctx) }
        val historyPrefs = ctx.getSharedPreferences("organizer_history", Context.MODE_PRIVATE)
        val historyBefore = historyPrefs.getString("events", null)
        val usage = AlbumUsageTracker.getInstance(ctx)
        val oldOnboarding = prefs.hasCompletedOnboarding
        val oldDisclaimer = prefs.hasAcknowledgedDisclaimer
        val oldMode = prefs.recommendMode
        val oldStyle = prefs.swipeStyle
        val oldTagMode = prefs.tagSelectionMode
        val oldGlass = prefs.liquidGlassLabEnabled
        val oldReviewed = prefs.totalReviewedCount
        val oldDeleted = prefs.totalDeletedCount
        val nonce = UUID.randomUUID().toString().take(8)
        val album = "Pending-src-$nonce"
        val destination = "Pending-dst-$nonce"
        val name = "pending-photo-$nonce.jpg"
        val path = "Pictures/$destination/"
        val owned = linkedSetOf<Uri>()
        var sourceUri: Uri? = null
        var sourceBytes: ByteArray? = null
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            prefs.swipeStyle = SwipeStyle.SHUFFLE
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.liquidGlassLabEnabled = false
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            val source = seed(album, name, 0xffc96fa0.toInt(), owned).also { sourceUri = it }
            val other = if (operation == Operation.DISPOSE) {
                seed(album, "pending-photo-$nonce-second.jpg", 0xffc96fa0.toInt(), owned)
            } else null
            val destinationSeed = if (archive) seed(destination, "target-$nonce.jpg", 0xff2a5774.toInt(), owned) else null
            val originalBytes = readBytes(source).also { sourceBytes = it }
            val otherBytes = other?.let(::readBytes)
            val initialRows = mediaRows().toSet()
            check(initialRows.map { it.uri }.toSet() == owned)
            val identityByUri = runBlocking { LocalImageRepository(ctx).loadAllData() }
                .allImages.associate { it.uri to it.mediaIdentityKey() }
            val sourceIdentity = identityByUri.getValue(source)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                click("选择图集")
                click(album)
                click("开始整理")
                await("persisted starting checkpoint") { engine.getCheckpoint(album) != null }
                val checkpoint = checkNotNull(engine.getCheckpoint(album))
                val groups = checkpoint.first
                val memberKeys = groups.flatMap { prefs.getGroupImageIds(album, it).orEmpty() }
                check(checkpoint.second == 0)
                if (other == null) {
                    check(groups.size == 1 && memberKeys == listOf(sourceIdentity))
                    awaitFront(source)
                }

                fun checkPending() {
                    check(engine.getCheckpoint(album) == checkpoint) { "Pending action changed the checkpoint" }
                    check(prefs.getAlbumPermanentlyProcessedGroups(album).isEmpty()) { "Pending action completed the group" }
                    check(!prefs.isAlbumCleanupCompleted(album))
                    check(runBlocking {
                        bin.readRecycleBinForReview().isEmpty() &&
                            manager.copyEvidenceStore.loadAll()[source.toString()] == null
                    })
                    check(mediaRows().toSet() == initialRows)
                }

                fun queue() {
                    swipeFront(scenario, source, down = archive)
                    if (archive) {
                        // A unique primary-volume album shows its name and parent folder.
                        // The full path and volume disambiguator are reserved for shared names.
                        await("archive picker for $destination", diagnostics = ::visibleUi) {
                            label("选择相册") != null && label(destination) != null
                        }
                        click(destination)
                        await("archive pending visible", timeoutMs = 2_500) {
                            label("待归档至「$destination」") != null && label("撤销") != null
                        }
                        val pending = checkNotNull(manager.getLastPendingArchive())
                        check(pending.albumId == destination && pending.imageUri == source.toString())
                        val target = checkNotNull(pending.copyTarget)
                        check(!target.ambiguous && target.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY &&
                            target.relativePath?.trimEnd('/') == path.trimEnd('/')) {
                            "Expected primary $path, queued $target. ${visibleUi()}"
                        }
                    } else {
                        await("recycle pending visible", timeoutMs = 2_500) {
                            label("单张：将移入回收站") != null && label("撤销单张") != null
                        }
                    }
                    checkPending()
                }

                if (operation == Operation.DISPOSE) {
                    val originals = setOf(source, checkNotNull(other))
                    check(memberKeys.size == 2 && memberKeys.toSet() == originals.map(identityByUri::getValue).toSet()) {
                        "The starting cleanup batch did not include both fixture photos: $memberKeys"
                    }
                    val first = originals.single { identityByUri.getValue(it) == memberKeys.first() }
                    val second = originals.single { it != first }
                    val firstKey = identityByUri.getValue(first)
                    val originalUris = originals.mapTo(hashSetOf(), Uri::toString)
                    val gesture = frontSwipe(scenario, first, down = false)
                    PendingDeleteTestHook.reset()
                    PendingDeleteTestHook.armBeforeWrite(firstKey)
                    try {
                        gesture()
                        await("first photo write parked") { PendingDeleteTestHook.isWriteParked(firstKey) }
                        awaitFront(second)
                        checkPending()

                        click("设置")
                        openAboutFromSettings(scenario)
                        await("About reached and Deck composition removed") {
                            label("检查更新") != null && frontIdentity() == null
                        }
                        click("返回")
                        await("returned to Settings from About") {
                            label("检查更新") == null && label("关于 Tabula") != null && label("返回") != null
                        }
                        click("返回")
                        await("returned to Deck with pending commit or restored source") {
                            label("返回") == null && (label("正在确认整理结果…") != null ||
                                frontIdentity() in originalUris)
                        }
                        check(PendingDeleteTestHook.isWriteParked(firstKey))
                        // Same real up-swipe a second time. In the regression it lands on the
                        // wrongly restored old card; on the waiting screen it must have no effect.
                        gesture()
                        var prematurelyEditable = false
                        val deadline = SystemClock.uptimeMillis() + 850
                        while (SystemClock.uptimeMillis() < deadline) {
                            prematurelyEditable = prematurelyEditable || label("撤销单张") != null ||
                                frontIdentity() in originalUris
                            SystemClock.sleep(50)
                        }
                        check(!prematurelyEditable && label("正在确认整理结果…") != null) {
                            "The pending original became available for a second action"
                        }
                        checkPending()
                    } finally {
                        PendingDeleteTestHook.releaseBeforeWrite()
                    }
                    await("first original reached the recycle bin") {
                        runBlocking { bin.readRecycleBinForReview().map { it.uri } == listOf(first) }
                    }
                    awaitFront(second)
                    check(prefs.getAlbumPermanentlyProcessedGroups(album).isEmpty())
                    frontSwipe(scenario, second, down = false, horizontal = true)()
                    await("same two-photo batch completed after reviewing its remaining photo") {
                        prefs.getAlbumPermanentlyProcessedGroups(album) == groups.toSet() &&
                            prefs.isAlbumCleanupCompleted(album) && engine.getCheckpoint(album) == null &&
                            label("已浏览 2 张照片") != null
                    }
                    SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 250)
                    check(PendingDeleteTestHook.drain().filter { it.imageKey in memberKeys }.map { it.imageKey } == listOf(firstKey))
                    check(runBlocking {
                        bin.readRecycleBinForReview().map { it.uri } == listOf(first) && bin.pendingDeletionUris().isEmpty()
                    })
                    // The global counters record the committed move once. The local
                    // completion receipt above also includes the retained last photo.
                    check(prefs.totalReviewedCount == oldReviewed + 1 && prefs.totalDeletedCount == oldDeleted + 1)
                    check(mediaRows().toSet() == initialRows && readBytes(source).contentEquals(originalBytes))
                    check(readBytes(checkNotNull(other)).contentEquals(checkNotNull(otherBytes)))
                    println("CleanupPending disposal binned=$first kept=$second groups=$groups reviewed=2")
                    return@use
                }

                queue()
                if (operation == Operation.MISSING_DESTINATION) {
                    val missing = checkNotNull(destinationSeed)
                    check(ctx.contentResolver.delete(missing, null, null) == 1)
                    check(owned.remove(missing))
                    check(manager.getLastPendingArchive() != null) { "Destination removal missed the undo window" }
                    val failure = "图集位置已更改或无法访问 · $destination"
                    await("archive rejection recorded") { runBlocking { OrganizerHistory.read(ctx) }.any { it.title == failure } }
                    awaitFront(source)
                    check(prefs.currentCleanupAlbumId == album)
                    check(engine.getCheckpoint(album) == checkpoint)
                    check(prefs.getAlbumPermanentlyProcessedGroups(album).isEmpty())
                    check(!prefs.isAlbumCleanupCompleted(album))
                    check(runBlocking {
                        manager.copyEvidenceStore.loadAll()[source.toString()] == null &&
                            bin.readRecycleBinForReview().isEmpty()
                    })
                    check(mediaRows().toSet() == initialRows.filterNot { it.uri == missing }.toSet())
                } else {
                    click(if (archive) "撤销" else "撤销单张")
                    awaitFront(source)
                    check(prefs.currentCleanupAlbumId == album)
                    check(manager.getLastPendingArchive() == null)
                    checkPending()
                    check(runBlocking { OrganizerHistory.read(ctx) } == originalHistory)
                    queue()
                    await("confirmed operation and finished cleanup group", diagnostics = {
                        "checkpoint=${engine.getCheckpoint(album)} " +
                            "processed=${prefs.getAlbumPermanentlyProcessedGroups(album)}"
                    }) {
                        val committed = runBlocking {
                            if (archive) manager.copyEvidenceStore.loadAll()[source.toString()] != null
                            else bin.readRecycleBinForReview().any { it.uri == source }
                        }
                        val finished = prefs.getAlbumPermanentlyProcessedGroups(album) == groups.toSet()
                        // The data read can suspend. Re-read if completion advanced during the read.
                        if (finished && !committed) {
                            check(runBlocking {
                                if (archive) manager.copyEvidenceStore.loadAll()[source.toString()] != null
                                else bin.readRecycleBinForReview().any { it.uri == source }
                            }) { "The last group completed without a confirmed operation" }
                        }
                        committed && finished && prefs.isAlbumCleanupCompleted(album) && engine.getCheckpoint(album) == null
                    }
                    await("completed single-photo batch reports reviewed count") { label("已浏览 1 张照片") != null }
                    if (archive) {
                        val proof = checkNotNull(runBlocking { manager.copyEvidenceStore.loadAll()[source.toString()] })
                        val copy = mediaRows().single { it.uri.toString() == proof.destinationUri }
                        check(copy.albumPath == path && copy.name == name && copy.owner == ctx.packageName)
                        check(readBytes(copy.uri).contentEquals(originalBytes))
                        check(runBlocking { bin.readRecycleBinForReview().isEmpty() })
                    } else {
                        check(mediaRows().toSet() == initialRows) { "Moving to the app bin changed original MediaStore rows" }
                    }
                }
                check(readBytes(source).contentEquals(originalBytes))
                println("CleanupPending operation=$operation album=$album source=$source groups=$groups")
            }
        } finally {
            try {
                sourceUri?.let { source ->
                    sourceBytes?.let { content ->
                        mediaRows().filter { it.uri != source && it.albumPath == path && it.name == name &&
                            it.owner == ctx.packageName && readBytes(it.uri).contentEquals(content) }
                            .forEach { ctx.contentResolver.delete(it.uri, null, null) }
                    }
                    runBlocking {
                        val entries = bin.readRecycleBinForReview().filter { it.uri in owned }
                        if (entries.isNotEmpty()) bin.removeAllFromRecycleBin(entries)
                        manager.clearDeletedUris(setOf(source.toString()))
                    }
                }
            } finally {
                try {
                    owned.forEach { ctx.contentResolver.delete(it, null, null) }
                    usage.clearAlbumRecords(destination)
                    val groupIds = prefs.getAlbumGroupIds(album)
                    engine.exitCleanupMode()
                    engine.clearCheckpoint(album)
                    engine.resetAlbumState(album)
                    val cleanup = ctx.getSharedPreferences("tabula_album_cleanup", Context.MODE_PRIVATE).edit()
                        .remove("total_images_$album")
                    groupIds.forEach {
                        cleanup.remove("group_size_${album}_$it")
                        cleanup.remove("group_images_${album}_$it")
                    }
                    check(cleanup.commit())
                    check(historyPrefs.edit().putString("events", historyBefore).commit())
                } finally {
                    ins.runOnMainSync {
                        CardLiveBadgeProbe.enabled = false
                        CardLiveBadgeProbe.active = null
                    }
                    prefs.hasCompletedOnboarding = oldOnboarding
                    prefs.hasAcknowledgedDisclaimer = oldDisclaimer
                    prefs.recommendMode = oldMode
                    prefs.swipeStyle = oldStyle
                    prefs.tagSelectionMode = oldTagMode
                    prefs.liquidGlassLabEnabled = oldGlass
                    if (operation == Operation.DISPOSE) {
                        PendingDeleteTestHook.releaseBeforeWrite()
                        PendingDeleteTestHook.reset()
                        prefs.totalReviewedCount = oldReviewed
                        prefs.totalDeletedCount = oldDeleted
                    }
                }
            }
        }
    }

    private fun label(text: String, contains: Boolean = false): AccessibilityNodeInfo? = nodes().firstOrNull {
        val labels = listOfNotNull(it.text?.toString(), it.contentDescription?.toString())
        it.isVisibleToUser && labels.any { label -> if (contains) text in label else text == label }
    }

    private fun click(text: String, contains: Boolean = false) {
        await("clickable $text", diagnostics = ::visibleUi) { label(text, contains) != null }
        val node = generateSequence(label(text, contains)) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
        check(checkNotNull(node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Click rejected for $text. ${visibleUi()}" }
    }

    private fun visibleUi(): String = nodes().asSequence()
        .filter { it.isVisibleToUser && it.packageName?.toString() == ctx.packageName }
        .flatMap { sequenceOf(it.text, it.contentDescription) }
        .filterNotNull().map(CharSequence::toString).distinct().take(40).joinToString(prefix = "UI=[", postfix = "]")

    private fun awaitFront(uri: Uri): CardLiveBadgeObservation {
        var front: CardLiveBadgeObservation? = null
        await("settled original $uri", timeoutMs = 35_000, diagnostics = { "front=$front" }) {
            ins.runOnMainSync { front = CardLiveBadgeProbe.active?.invoke() }
            front?.let { it.photoUri == uri.toString() && it.settled && it.photoDecoded && it.imageWindow != null } == true &&
                label("选择图集") != null && label("开始整理") == null
        }
        return checkNotNull(front)
    }

    private fun swipeFront(scenario: ActivityScenario<MainActivity>, uri: Uri, down: Boolean) {
        frontSwipe(scenario, uri, down)()
    }

    private fun frontSwipe(
        scenario: ActivityScenario<MainActivity>,
        uri: Uri,
        down: Boolean,
        horizontal: Boolean = false
    ): () -> Unit {
        val rect = checkNotNull(awaitFront(uri).imageWindow)
        val screen = IntArray(2)
        val window = IntArray(2)
        var displayTop = 0
        var displayBottom = 0
        scenario.onActivity {
            it.window.decorView.getLocationOnScreen(screen)
            it.window.decorView.getLocationInWindow(window)
            val display = it.windowManager.currentWindowMetrics.bounds
            displayTop = display.top
            displayBottom = display.bottom
        }
        val x = rect.left + rect.width / 2 + screen[0] - window[0]
        val y = rect.top + rect.height / 2 + screen[1] - window[1]
        if (horizontal) {
            val reach = rect.width / 4
            return { swipe(x + reach, y, x - reach, y) }
        }
        val end = y + (if (down) 1 else -1) * rect.height * 2 / 3
        val targetY = end.coerceIn(displayTop + 72, displayBottom - 72)
        return { swipe(x, y, x, targetY) }
    }

    private fun frontIdentity(): String? {
        var identity: String? = null
        ins.runOnMainSync { identity = CardLiveBadgeProbe.active?.invoke()?.photoUri }
        return identity
    }

    private fun openAboutFromSettings(scenario: ActivityScenario<MainActivity>) {
        await("Settings page") { label("显示设置") != null }
        val viewport = android.graphics.Rect()
        scenario.onActivity { viewport.set(it.windowManager.currentWindowMetrics.bounds) }
        repeat(8) {
            if (label("关于 Tabula") != null) {
                click("关于 Tabula")
                return
            }
            val x = viewport.centerX()
            swipe(x, viewport.top + viewport.height() * 4 / 5, x, viewport.top + viewport.height() / 4)
            SystemClock.sleep(250)
        }
        click("关于 Tabula")
    }

    private fun seed(album: String, name: String, color: Int, owned: MutableSet<Uri>): Uri {
        val resolver = ctx.contentResolver
        val uri = checkNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$album/")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        owned.add(uri)
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        return uri
    }

    private fun mediaRows(): List<MediaRow> {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME
        )
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        return checkNotNull(ctx.contentResolver.query(collection, columns, args, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    add(MediaRow(ContentUris.withAppendedId(volume, cursor.getLong(1)),
                        cursor.getString(2), cursor.getString(3), cursor.getString(4)))
                }
            }
        }
    }

    private fun readBytes(uri: Uri): ByteArray =
        checkNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }
}
