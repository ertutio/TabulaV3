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
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.balance.Ticket
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumManager.ArchiveCommitOutcome
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.LocalImageRepository
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class ArchiveEmptyDestinationDeviceTest {
    private enum class Scenario { FRESH, CONFLICT, RECREATED, SOURCE_EDITED, SOURCE_REMOVED }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val repository = LocalImageRepository(context)

    @Test fun freshEmpty() = exercise(Scenario.FRESH)
    @Test fun sameNameConflict() = exercise(Scenario.CONFLICT)
    @Test fun recreatedEmpty() = exercise(Scenario.RECREATED)
    @Test fun changedSource() = exercise(Scenario.SOURCE_EDITED)
    @Test fun removedSource() = exercise(Scenario.SOURCE_REMOVED)

    private fun exercise(scenario: Scenario) = runBlocking {
        check(Build.VERSION.SDK_INT == 35 && context.packageName in setOf(
            "com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"
        )) { "Use the API 35 emulator and an isolated candidate package" }
        val emulator = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(emulator == "1") { "Only a dedicated emulator may run this test" }
        check(context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(rows().isEmpty()) { "The emulator image table must be empty before seeding fixtures" }

        val nonce = UUID.randomUUID().toString()
        val albumName = "空目标-$nonce"
        val sourceName = "archive-source-$nonce.png"
        val sourcePath = "Pictures/SyntheticArchive-$nonce/"
        val targetPath = "Pictures/Tabula/$albumName/"
        val otherPath = "Pictures/Alternate/$albumName/"
        val photo = png(48, 64, 0xffa44251.toInt())
        val edited = png(512, 128, 0xff167a9c.toInt())
        check(edited.size != photo.size)

        val manager = AlbumManager.getInstance(context)
        val fixtures = mutableMapOf<Uri, ByteArray>()
        var sourceUri: Uri? = null
        var actionId: String? = null
        var ownsAlbumMetadata = false
        try {
            fun insert(path: String, name: String, content: ByteArray): Uri =
                insertPhoto(path, name, content).also { fixtures[it] = content }

            val uri = insert(sourcePath, sourceName, photo).also { sourceUri = it }
            insert(sourcePath, "neighbor-$nonce.png", png(32, 32, 0xff7a9615.toInt()))
            manager.initialize()
            check(manager.albums.value.none { it.id == albumName } && manager.getLastPendingArchive() == null)
            val chosen = manager.createAlbum(albumName)
            ownsAlbumMetadata = true
            val target = requireNotNull(chosen.copyTarget)
            check(chosen.imageCount == 0 && target.creationId != null &&
                target.relativePath?.trimEnd('/') == targetPath.trimEnd('/') &&
                target.volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY)
            check(rows().none { it.path == targetPath || it.path == otherPath })
            val source = repository.loadAllData().allImages.single { it.uri == uri }
            val pending = manager.queueSelectedArchive(source, chosen, Ticket.None)
            actionId = pending.id
            check(pending.selectedSource == source && pending.copyTarget == target)

            val reason = when (scenario) {
                Scenario.FRESH -> null
                Scenario.CONFLICT -> {
                    insert(targetPath, "canonical-$nonce.png", png(36, 36, 0xffcf8a47.toInt()))
                    insert(otherPath, "collision-$nonce.png", png(36, 36, 0xff4baa72.toInt()))
                    // Leave the selection-time album list stale. Commit must inspect MediaStore again.
                    "图集位置已更改，请重新选择"
                }
                Scenario.RECREATED -> {
                    // Exercise private metadata removal and recreation without a filesystem operation.
                    manager.deleteAlbum(albumName)
                    val replacement = manager.createAlbum(albumName)
                    val replacementTarget = requireNotNull(replacement.copyTarget)
                    check(replacement.id == chosen.id && replacementTarget.relativePath == target.relativePath &&
                        replacementTarget.creationId != null && replacementTarget.creationId != target.creationId)
                    check(rows().none { it.path == targetPath })
                    "空图集已更改，请重新选择"
                }
                Scenario.SOURCE_EDITED -> {
                    setPending(uri, true)
                    requireNotNull(resolver.openOutputStream(uri, "rwt")).use { it.write(edited) }
                    setPending(uri, false)
                    check(bytes(uri).contentEquals(edited))
                    withTimeout(10_000) {
                        while (repository.loadAllData().allImages.single { it.uri == uri }.size == source.size) {
                            delay(100)
                        }
                    }
                    fixtures[uri] = edited
                    "原图已更改或无法访问"
                }
                Scenario.SOURCE_REMOVED -> {
                    check(resolver.delete(uri, null, null) == 1)
                    check(repository.loadAllData().allImages.none { it.uri == uri })
                    fixtures.remove(uri)
                    "原图已更改或无法访问"
                }
            }
            val before = rows().associateBy { it.uri }
            check(before.keys == fixtures.keys)
            check(manager.copyEvidenceStore.loadAll()[uri.toString()] == null)

            val receipt = manager.commitPendingArchiveWithReceipt(pending.id)
            val after = rows().associateBy { it.uri }
            check(after.filterKeys { it in before } == before) { "An existing image moved or vanished" }
            fixtures.forEach { (id, contents) -> check(bytes(id).contentEquals(contents)) }
            val newRows = after - before.keys
            val proof = manager.copyEvidenceStore.loadAll()[uri.toString()]
            if (reason == null) {
                check(receipt.outcome == ArchiveCommitOutcome.COMMITTED && receipt.evidenceRecorded && !receipt.reused)
                val copy = newRows.values.single()
                check(copy.path == targetPath && copy.name == sourceName && receipt.destinationUri == copy.uri.toString())
                check(bytes(copy.uri).contentEquals(photo))
                val record = requireNotNull(proof)
                check(record.albumId == albumName && record.destinationUri == copy.uri.toString() &&
                    record.byteCount == photo.size.toLong() && record.sha256Hex == sha256(photo))
                check(manager.getSourceImagesForAlbum(albumName) == listOf(uri))
            } else {
                check(receipt.outcome == ArchiveCommitOutcome.COPY_FAILED && receipt.failureReason == reason &&
                    receipt.destinationUri == null && !receipt.evidenceRecorded) { "Unexpected archive result: $receipt" }
                check(newRows.isEmpty() && proof == null && manager.getSourceImagesForAlbum(albumName).isEmpty())
            }
            check(manager.getLastPendingArchive() == null)
            println("ArchiveEmptyDestination $scenario selected=$targetPath receipt=$receipt retained=${before.keys}")
        } finally {
            try {
                actionId?.let { manager.cancelPendingArchive(it) }
                sourceUri?.let { source ->
                    // Verify ownership and byte identity even after a regression creates a copy in the wrong path.
                    rows().filter { it.uri != source && it.name == sourceName && it.owner == context.packageName }
                        .filter {
                            val content = bytes(it.uri)
                            content.contentEquals(photo) || content.contentEquals(edited)
                        }
                        .forEach { resolver.delete(it.uri, null, null) }
                    manager.clearDeletedUris(setOf(source.toString()))
                }
            } finally {
                try {
                    fixtures.keys.forEach { resolver.delete(it, null, null) }
                } finally {
                    if (ownsAlbumMetadata) {
                        manager.deleteAlbum(albumName)
                        AlbumUsageTracker.getInstance(context).clearAlbumRecords(albumName)
                    }
                }
            }
        }
    }

    private data class Row(
        val uri: Uri, val name: String, val path: String, val owner: String?,
        val pending: Boolean, val trashed: Boolean
    )

    private fun rows(): List<Row> {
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
            buildList {
                while (cursor.moveToNext()) {
                    val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    add(Row(ContentUris.withAppendedId(volume, cursor.getLong(1)),
                        cursor.getString(2), cursor.getString(3), cursor.getString(4),
                        cursor.getInt(5) != 0, cursor.getInt(6) != 0))
                }
            }
        }
    }

    private fun insertPhoto(path: String, name: String, data: ByteArray): Uri {
        val media = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(media, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(data) }
            setPending(uri, false)
            return uri
        } catch (failure: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }

    private fun setPending(uri: Uri, pending: Boolean) {
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, if (pending) 1 else 0)
        }, null, null) == 1)
    }

    private fun png(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun bytes(uri: Uri): ByteArray = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private fun sha256(content: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
}
