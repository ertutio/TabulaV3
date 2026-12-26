package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import com.tabula.v3.data.balance.Ticket
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.projectSnapshot
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Disposable emulator only. The parent runner supplies read access. No system delete request. */
class RecycleJourneyDeviceTest : ViewerGlassDeviceFixture() {
    private val resolver get() = ctx.contentResolver
    private val repository by lazy { LocalImageRepository(ctx) }
    private val bin by lazy { RecycleBinManager.getInstance(ctx) }

    @Test fun drawUndoThenRestoreFromBin() = journey(SwipeStyle.DRAW, viaHistory = false)
    @Test fun shuffleRestoreFromHistory() = journey(SwipeStyle.SHUFFLE, viaHistory = true)

    private fun journey(style: SwipeStyle, viaHistory: Boolean) {
        requireIsolatedDevice()
        val oldStyle = prefs.swipeStyle
        val historyBefore = history()
        check(historyBefore.size < 100) { "Do not evict previous history" }
        val owned = mutableSetOf<Uri>()
        val traced = BurstCommitTestHook.traceUndo
        try {
            BurstCommitTestHook.traceUndo = true
            prefs.swipeStyle = style
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            startDeck(glassEnabled = true, FixtureTone.BRIGHT, FixtureTone.DARK)
            val first = openCard()
            val second = otherFixture(first)
            owned.addAll(listOf(first.uri, second.uri))
            closeViewer()

            val before = media()
            check(before.keys == owned && before.values.all { it.live && it.owner == ctx.packageName })
            val digests = owned.associateWith(::digest)
            fun originalsIntact() {
                check(media() == before && owned.associateWith(::digest) == digests)
                check(runBlocking { bin.pendingDeletionUris().isEmpty() })
            }
            fun visible() = runBlocking {
                projectSnapshot(repository.loadAllData(), bin.readRecycleBinForReview())
                    .allImages.map { it.uri }.toSet()
            }
            fun sendToBin() {
                val card = requireNotNull(front(first.uri).imageWindow)
                val x = (card.left + card.right) / 2
                swipe(x, card.top + card.height * 7 / 10, x, card.top + card.height / 9)
                await("single delete pending") { label("撤销单张") != null }
            }

            if (!viaHistory) {
                check(records().isEmpty() && history() == historyBefore) {
                    "Startup changed baseline: before=$historyBefore records=${records()} after=${history()}"
                }
                sendToBin()
                val pendingAt = SystemClock.uptimeMillis()
                val pressed = requireNotNull(label("撤销单张"))
                ins.runOnMainSync {
                    val metrics = activity.windowManager.currentWindowMetrics
                    val nav = metrics.windowInsets.getInsets(android.view.WindowInsets.Type.navigationBars())
                    val safe = Rect(metrics.bounds).apply { inset(nav.left, nav.top, nav.right, nav.bottom) }
                    BurstCommitTestHook.traceUndo {
                        "early tap $pressed safe=$safe focus=${activity.hasWindowFocus()} package=${activity.packageName}"
                    }
                    check(activity.hasWindowFocus() && safe.contains(pressed))
                }
                tap(pressed.centerX(), pressed.centerY())
                val tappedAt = SystemClock.uptimeMillis()
                await("first action consumed") { label("撤销单张") == null }
                front(first.uri)
                val frontAt = SystemClock.uptimeMillis()
                SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 250L)
                val remaining = label("撤销单张")
                val deleted = records()
                val afterUndo = history()
                check(remaining == null && deleted.isEmpty() && afterUndo == historyBefore) {
                    var observed: CardLiveBadgeObservation? = null
                    ins.runOnMainSync { observed = CardLiveBadgeProbe.active?.invoke() }
                    "Undo single: first=${first.uri} second=${second.uri} pressed=$pressed " +
                        "tapMs=${tappedAt - pendingAt} firstSeenMs=${frontAt - tappedAt} " +
                        "remaining=$remaining current=${observed?.photoUri} settled=${observed?.settled} " +
                        "records=${deleted.map { it.uri }} historyBefore=$historyBefore historyAfter=$afterUndo"
                }
                front(first.uri)
                check(visible() == owned)
                originalsIntact()
            }
            sendToBin()
            await("swipe committed for the original front card") {
                records().singleOrNull()?.uri == first.uri && label("撤销单张") == null
            }
            front(second.uri)
            check(visible() == setOf(second.uri))
            val removed = records().single()
            check(removed.displayName == first.name && removed.deletedAt > 0)
            val entry = history().single { it.rows.isNotEmpty() }
            check(entry.rows == listOf(removed) && entry.title == "移入回收站 · 1 张")
            check(entry.detail.contains(first.name) && entry.detail.contains("可撤销 1 张"))
            originalsIntact()

            if (viaHistory) {
                press("设置")
                press("整理历史")
                await("history identifies removed photo") {
                    label(entry.title) != null && nodes().any {
                        it.isVisibleToUser && it.text?.toString()?.contains(first.name) == true
                    }
                }
                press("撤销移入 · 1 张")
            } else {
                press("回收站")
                await("bin contains one item") { label("1 项待处理") != null }
                shot("recycle-before-item")
                val position = press(first.name)
                BurstCommitTestHook.traceUndo {
                    "item=$position nodes=" + nodes().mapNotNull { node ->
                        node.contentDescription?.let { "$it:${bounds(node)}" }
                    }
                }
                try {
                    await("opened the only recycle-bin photo", 8000) { label("1 / 1") != null }
                    shot("recycle-preview")
                    press("恢复")
                } catch (problem: Throwable) {
                    shot("recycle-open-failure")
                    throw problem
                }
                await("bin now empty") { label("回收站空空如也") != null }
            }
            await("one restore recorded for the same photo") {
                records().isEmpty() && history().any { it.title == "已恢复到图库 · 1 张" && it.detail == first.name }
            }
            val after = history()
            val result = after.single { it.detail == first.name }
            check(result.rows.isEmpty() && result.title == "已恢复到图库 · 1 张" && after - result == historyBefore)
            check(visible() == owned)
            originalsIntact()
            if (viaHistory) {
                press("整理历史")
                await("history shows restore with no stale action") {
                    label(result.title) != null && label(first.name) != null && label("撤销移入 · 1 张") == null
                }
                press("关闭")
            }
            println("RecycleJourney style=$style viaHistory=$viaHistory restored=${first.uri} untouched=${second.uri}")
        } finally {
            BurstCommitTestHook.traceUndo = traced
            try {
                if (owned.isNotEmpty()) {
                    ins.runOnMainSync { activity.finish() }
                    ins.waitForIdleSync()
                    runBlocking {
                        val leftovers = bin.readRecycleBinForReview().filter { it.uri in owned }
                        if (leftovers.isNotEmpty()) bin.removeAllFromRecycleBin(leftovers)
                    }
                }
            } finally {
                ins.runOnMainSync {
                    CardLiveBadgeProbe.enabled = false
                    CardLiveBadgeProbe.active = null
                }
                prefs.swipeStyle = oldStyle
            }
        }
    }

    @Test fun projectedZeroCountStillHasPhysicalDestination() = runBlocking {
        requireIsolatedDevice()
        val nonce = UUID.randomUUID()
        val name = "Projected-$nonce"
        val path = "Pictures/Physical/$name/"
        val sourceName = "source-$nonce.png"
        val manager = AlbumManager.getInstance(ctx)
        val owned = mutableSetOf<Uri>()
        var action: String? = null
        var originalDigest: String? = null
        try {
            val original = seed("Pictures/Source-$nonce/", sourceName, 0xff743232.toInt()).also { owned.add(it) }
            val sole = seed(path, "only-$nonce.png", 0xff113355.toInt()).also { owned.add(it) }
            val before = media()
            val digests = owned.associateWith(::digest)
            originalDigest = digests.getValue(original)
            check(before.keys == owned && digests.values.distinct().size == 2)
            val raw = repository.loadAllData()
            val physical = raw.systemBuckets.single { it.name == name }
            check(physical.imageCount == 1 && physical.coverImageId == ContentUris.parseId(sole))
            bin.addToRecycleBin(raw.allImages.single { it.uri == sole })
            val stored = bin.readRecycleBinForReview()
            check(stored.single().uri == sole)
            val projected = projectSnapshot(raw, stored)
            val bucket = projected.systemBuckets.single { it.name == name }
            check(bucket.imageCount == 0 && bucket.coverImageId == null)
            val source = projected.allImages.single()
            check(source.uri == original)
            manager.initialize(projected.systemBuckets)
            check(manager.getLastPendingArchive() == null)
            val selected = manager.albums.value.single { it.name == name }
            val target = requireNotNull(selected.copyTarget)
            check(selected.imageCount == 0 && target.relativePath == path.trimEnd('/') &&
                target.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val pending = manager.queueSelectedArchive(source, selected, Ticket.None)
            action = pending.id
            val receipt = manager.commitPendingArchiveWithReceipt(pending.id)
            check(receipt.outcome == AlbumManager.ArchiveCommitOutcome.COMMITTED &&
                receipt.evidenceRecorded && !receipt.reused) { "Physical bucket rejected: $receipt" }
            val after = media()
            check(after.filterKeys { it in owned } == before && owned.associateWith(::digest) == digests)
            val copy = (after - owned).values.single()
            check(copy.live && copy.path == path && copy.name == sourceName && copy.owner == ctx.packageName)
            check(receipt.destinationUri == copy.uri.toString() && digest(copy.uri) == originalDigest)
            val proof = requireNotNull(manager.copyEvidenceStore.loadAll()[original.toString()])
            check(proof.albumId == name && proof.destinationUri == receipt.destinationUri &&
                proof.sha256Hex == originalDigest && manager.getSourceImagesForAlbum(name) == listOf(original))
            check(bin.readRecycleBinForReview() == stored && bin.pendingDeletionUris().isEmpty())
            val finalSnapshot = projectSnapshot(repository.loadAllData(), stored)
            check(finalSnapshot.allImages.map { it.uri }.toSet() == setOf(original, copy.uri))
            check(finalSnapshot.systemBuckets.single { it.name == name }.imageCount == 1)
            check(manager.getLastPendingArchive() == null)
            println("RecycleJourney projected=0 source=$original retained=$sole copy=${copy.uri} path=$path")
        } finally {
            try {
                action?.let { manager.cancelPendingArchive(it) }
                bin.removeAllFromRecycleBin(bin.readRecycleBinForReview().filter { it.uri in owned })
                owned.firstOrNull()?.let { manager.clearDeletedUris(setOf(it.toString())) }
                AlbumUsageTracker.getInstance(ctx).clearAlbumRecords(name)
                media().values.filter {
                    it.uri !in owned && it.owner == ctx.packageName && it.name == sourceName &&
                        it.path == path && digest(it.uri) == originalDigest
                }.forEach { resolver.delete(it.uri, null, null) }
            } finally {
                owned.forEach { resolver.delete(it, null, null) }
            }
        }
    }

    private fun records() = runBlocking { bin.readRecycleBinForReview() }
    private fun history() = runBlocking { OrganizerHistory.read(ctx) }

    private fun front(uri: Uri): CardLiveBadgeObservation {
        var current: CardLiveBadgeObservation? = null
        await("settled front $uri", diagnostics = { "last=$current" }) {
            ins.runOnMainSync { current = CardLiveBadgeProbe.active?.invoke() }
            current?.let { it.photoUri == uri.toString() && it.settled && it.photoDecoded && it.imageWindow != null } == true
        }
        return requireNotNull(current)
    }

    private fun label(value: String): Rect? = nodes().firstOrNull {
        it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.isEnabled &&
            (it.text?.toString() == value || it.contentDescription?.toString() == value)
    }?.let(::bounds)?.takeUnless { it.isEmpty }

    private fun press(value: String): Rect {
        var previous: Rect? = null
        await("stable $value") {
            val current = label(value)
            val ready = current != null && current == previous
            previous = current
            ready
        }
        return requireNotNull(previous).also { tap(it.centerX(), it.centerY()) }
    }

    private fun requireIsolatedDevice() {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName in setOf(
            "com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"
        ))
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1" && ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED)
        check(media().isEmpty()) { "Requires empty emulator image table including pending and trash" }
        check(records().isEmpty() && runBlocking { bin.pendingDeletionUris().isEmpty() })
    }

    private data class Row(val uri: Uri, val name: String, val path: String, val owner: String?, val live: Boolean)

    private fun media(): Map<Uri, Row> {
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED
        )
        val options = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val external = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return requireNotNull(resolver.query(external, columns, options, null)).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    val uri = ContentUris.withAppendedId(volume, cursor.getLong(1))
                    put(uri, Row(uri, cursor.getString(2), cursor.getString(3), cursor.getString(4),
                        cursor.getInt(5) == 0 && cursor.getInt(6) == 0))
                }
            }
        }
    }

    private fun digest(uri: Uri): String = requireNotNull(resolver.openInputStream(uri)).use {
        MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun seed(path: String, name: String, color: Int): Uri {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            val image = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
            try {
                image.eraseColor(color)
                requireNotNull(resolver.openOutputStream(uri)).use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                image.recycle()
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1)
            return uri
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }
}
