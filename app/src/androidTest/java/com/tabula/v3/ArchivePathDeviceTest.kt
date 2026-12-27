package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

class ArchivePathDeviceTest : ViewerGlassDeviceFixture() {
    private enum class Outcome { COMMIT, UNDO, VANISH }

    @Test fun commit() = exercise(Outcome.COMMIT, selectSecond = true)
    @Test fun commitFirst() = exercise(Outcome.COMMIT, selectSecond = false)
    @Test fun undo() = exercise(Outcome.UNDO, selectSecond = true)
    @Test fun vanish() = exercise(Outcome.VANISH, selectSecond = true)

    private fun exercise(outcome: Outcome, selectSecond: Boolean) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName in setOf(
            "com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"
        )) { "Use the API 35 emulator and an isolated candidate package" }
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "This test requires a dedicated emulator" }
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(rows().isEmpty()) { "The emulator image table must be empty before seeding fixtures" }

        val nonce = UUID.randomUUID().toString().take(8)
        val album = "归档目的地-$nonce"
        val pathA = "Pictures/区域A/$album/"
        val pathB = "Pictures/区域B/$album/"
        val targetPath = if (selectSecond) pathB else pathA
        val manager = AlbumManager.getInstance(ctx)
        val usage = AlbumUsageTracker.getInstance(ctx)
        val originalMode = prefs.tagSelectionMode
        val originalStyle = prefs.swipeStyle
        val fixtureTargets = mutableListOf<Uri>()
        var source: PhotoFixture? = null
        var sourceBytes: ByteArray? = null
        var started = false
        try {
            val first = insertPlaceholder(pathA, "placeholder-A-$nonce.png").also(fixtureTargets::add)
            val second = insertPlaceholder(pathB, "placeholder-B-$nonce.png").also(fixtureTargets::add)
            val targetUri = if (selectSecond) second else first
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.swipeStyle = SwipeStyle.DRAW
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            startDeck(glassEnabled = true, FixtureTone.BRIGHT)
            started = true
            val photo = openCard().also { source = it }
            val originalBytes = bytes(photo.uri).also { sourceBytes = it }
            val originals = (fixtureTargets + photo.uri).associateWith(::bytes)
            val originalRows = rows().associateBy { it.uri }
            check(originalRows.keys == originals.keys)
            check(!originalBytes.contentEquals(originals.getValue(targetUri)))
            closeViewer()
            await("source card ready after viewer") {
                var ready = false
                ins.runOnMainSync {
                    ready = CardLiveBadgeProbe.active?.invoke()?.let {
                        it.settled && it.photoDecoded && it.photoUri == photo.uri.toString()
                    } == true
                }
                ready
            }
            check(manager.getLastPendingArchive() == null)
            check(history(album).isEmpty() && runBlocking { evidence(manager, photo.uri) } == null)

            val screen = displayBounds()
            swipe(screen.centerX(), screen.top + screen.height() * 30 / 100,
                screen.centerX(), screen.top + screen.height() * 86 / 100)
            await("archive sheet with two location labels") {
                label("选择相册") != null && targetRow(pathA) != null && targetRow(pathB) != null
            }
            val rowA = bounds(requireNotNull(targetRow(pathA)))
            val rowB = bounds(requireNotNull(targetRow(pathB)))
            check(!rowA.isEmpty && !rowB.isEmpty && rowA != rowB)
            val choice = if (selectSecond) rowB else rowA
            tap(choice.centerX(), choice.centerY())

            await("archive pending for $targetPath", timeoutMs = 2_500) {
                manager.getLastPendingArchive() != null
            }
            val queued = requireNotNull(manager.getLastPendingArchive())
            check(queued.albumId == album && queued.albumName == album)
            check(queued.imageUri == photo.uri.toString() && queued.imageId == ContentUris.parseId(photo.uri))
            val target = requireNotNull(queued.copyTarget)
            check(!target.ambiguous && target.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY &&
                target.relativePath?.trimEnd('/') == targetPath.trimEnd('/')
            ) {
                "Selected $targetPath but queued ${queued.copyTarget}"
            }
            if (outcome == Outcome.VANISH) {
                check(ctx.contentResolver.delete(targetUri, null, null) == 1)
                check(fixtureTargets.remove(targetUri))
                check(rows().none { it.path == targetPath }) { "The selected media location still has a row" }
                check(manager.getLastPendingArchive()?.id == queued.id) { "Removal missed the undo window" }
            }
            await("pending message and undo", timeoutMs = 2_500) {
                label("待归档至「$album」") != null && label("撤销") != null
            }
            if (outcome == Outcome.UNDO) {
                // Wait for the snackbar spring to settle before measuring the hit target.
                SystemClock.sleep(550)
                val undo = bounds(requireNotNull(label("撤销")))
                tap(undo.centerX(), undo.centerY())
                await("undo returned to source", timeoutMs = 1_700) {
                    manager.getLastPendingArchive() == null && label("撤销") == null
                }
            }

            val result = when (outcome) {
                Outcome.COMMIT -> "已新建副本 · $album"
                Outcome.UNDO -> null
                Outcome.VANISH -> "图集位置已更改或无法访问 · $album"
            }
            SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 500L)
            if (result != null) await("archive history: $result") { history(album).isNotEmpty() }
            await("undo window closed") {
                manager.getLastPendingArchive() == null && label("撤销") == null
            }

            val after = rows()
            val retained = if (outcome == Outcome.VANISH) originals - targetUri else originals
            val copies = after.filterNot { it.uri in retained.keys }
            check(after.filter { it.uri in retained }.associateBy { it.uri } ==
                originalRows.filterKeys { it in retained }) { "An original media identity or path changed" }
            retained.forEach { (uri, content) -> check(bytes(uri).contentEquals(content)) }
            val log = history(album)
            check(log.map { it.title } == listOfNotNull(result)) { "Unexpected history: $log" }
            if (result != null) check(log.single().detail.contains(targetPath.trimEnd('/')))
            val receipt = runBlocking { evidence(manager, photo.uri) }
            if (outcome == Outcome.COMMIT) {
                val copy = copies.single()
                check(copy.path == targetPath && copy.name == photo.name)
                check(bytes(copy.uri).contentEquals(originalBytes))
                val proof = requireNotNull(receipt)
                check(proof.destinationUri == copy.uri.toString() && proof.albumId == album &&
                    proof.byteCount == originalBytes.size.toLong() && proof.sha256Hex == sha256(originalBytes))
                check(manager.getSourceImagesForAlbum(album) == listOf(photo.uri))
                check(log.single().detail.contains(copy.uri.toString()))
            } else {
                check(copies.isEmpty() && receipt == null && manager.getSourceImagesForAlbum(album).isEmpty())
                if (outcome == Outcome.VANISH) {
                    check(log.single().detail.contains("原图已保留"))
                    check(after.none { it.path == targetPath })
                } else {
                    check(openCard().identity == photo.identity)
                    closeViewer()
                }
            }
            val untreatedPath = if (selectSecond) pathA else pathB
            val untreatedUri = if (selectSecond) first else second
            check(after.filter { it.path == untreatedPath }.map { it.uri } == listOf(untreatedUri))
            println("ArchivePath $outcome selected=$targetPath retained=${retained.keys} copies=$copies history=$log")
        } finally {
            try {
                if (started) {
                    ins.runOnMainSync { activity.finish() }
                    ins.waitForIdleSync()
                }
                try {
                    val photo = source
                    val content = sourceBytes
                    if (photo != null && content != null) {
                        rows().filter { it.uri != photo.uri && it.name == photo.name && it.owner == ctx.packageName }
                            .filter { bytes(it.uri).contentEquals(content) }
                            .forEach { ctx.contentResolver.delete(it.uri, null, null) }
                        runBlocking { manager.clearDeletedUris(setOf(photo.uri.toString())) }
                    }
                } finally {
                    fixtureTargets.forEach { ctx.contentResolver.delete(it, null, null) }
                    usage.clearAlbumRecords(album)
                }
            } finally {
                ins.runOnMainSync {
                    CardLiveBadgeProbe.enabled = false
                    CardLiveBadgeProbe.active = null
                }
                prefs.tagSelectionMode = originalMode
                prefs.swipeStyle = originalStyle
            }
        }
    }

    private fun label(text: String): AccessibilityNodeInfo? =
        nodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == text }

    private fun targetRow(path: String): AccessibilityNodeInfo? {
        val location = "内部存储\n${path.trimEnd('/')}"
        val label = nodes().firstOrNull { it.isVisibleToUser && it.text?.toString()?.contains(location) == true }
        return generateSequence(label) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
    }

    private fun history(name: String) = runBlocking {
        OrganizerHistory.read(ctx).filter { it.title.endsWith(" · $name") }
    }

    private suspend fun evidence(manager: AlbumManager, uri: Uri) =
        manager.copyEvidenceStore.loadAll()[uri.toString()]

    private fun bytes(uri: Uri): ByteArray =
        requireNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun sha256(content: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }

    private data class Row(val uri: Uri, val name: String, val path: String, val owner: String?)

    private fun rows(): List<Row> {
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME
        )
        val options = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val external = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return requireNotNull(ctx.contentResolver.query(external, columns, options, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val collection = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    add(Row(ContentUris.withAppendedId(collection, cursor.getLong(1)),
                        cursor.getString(2), cursor.getString(3), cursor.getString(4)))
                }
            }
        }
    }

    private fun insertPlaceholder(path: String, name: String): Uri {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(0xff427570.toInt())
                requireNotNull(resolver.openOutputStream(uri)).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1)
            return uri
        } catch (failure: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }
}
