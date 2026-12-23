package com.tabula.v3.data.preferences

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.data.repository.matchesSameMediaIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream

internal data class BackupMatches(
    val pins: Set<String>,
    val photos: Map<String, ImageFile>
)

internal suspend fun photoFingerprint(image: ImageFile, salt: String, open: () -> InputStream?): String? {
    if (image.volumeName.isNullOrBlank() || image.size <= 0 || image.id <= 0) return null
    return try {
        open()?.use { stream ->
            val digest = backupDigest("photo/$salt")
            val buffer = ByteArray(64 * 1024)
            var bytes = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buffer)
                if (n < 0) break
                if (n == 0 || bytes + n > image.size) return null
                digest.update(buffer, 0, n)
                bytes += n
            }
            if (bytes == image.size) "$bytes:" + digest.digest().backupHex() else null
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

// If another file of the same size cannot be read, uniqueness is unknown.
internal suspend fun uniquePhotoMatches(
    wanted: Set<String>,
    gallery: List<ImageFile>,
    hash: suspend (ImageFile) -> String?
): Map<String, ImageFile> {
    val sizes = wanted.map { it.substringBefore(':').toLong() }.toSet()
    val unknownSizes = mutableSetOf<Long>()
    val matches = mutableMapOf<String, ImageFile>()
    val duplicates = mutableSetOf<String>()
    for (image in gallery) {
        if (image.size !in sizes) continue
        val key = hash(image)
        if (key == null) unknownSizes.add(image.size)
        else if (key in wanted && matches.put(key, image) != null) duplicates.add(key)
    }
    return matches.filter { (key, image) -> key !in duplicates && image.size !in unknownSizes }
}

internal class OrganizerBackupTransfer(private val context: Context) {
    private val prefs = AppPreferences.getInstance(context)
    private val store = prefs.backupStore()
    private val resolver = context.contentResolver
    private val albums = AlbumManager.getInstance(context)

    private fun visibleNames(): Set<String> = albums.albums.value
        .filterNot { it.isHidden || albums.isAlbumExcludedFromRecommend(it.id) }
        .map { it.name }.toSet()

    private suspend fun gallery(): List<ImageFile> {
        val bin = RecycleBinManager.getInstance(context)
        val recycled = bin.readRecycleBinForReview().groupBy { it.id }
        val pending = bin.pendingDeletionUris().toSet()
        val visible = visibleNames()
        return LocalImageRepository(context).getAllImages().filter {
            recycled[it.id].orEmpty().none(it::matchesSameMediaIdentity) &&
                it.uri !in pending && it.bucketDisplayName in visible
        }
    }

    private suspend fun hash(photo: ImageFile, salt: String) =
        photoFingerprint(photo, salt) { resolver.openInputStream(photo.uri) }

    suspend fun export(uri: Uri): String {
        require(DocumentsContract.isDocumentUri(context, uri))
        val file = store.snapshot()
        val pins = prefs.pinnedAlbumNames
        val retained = prefs.stagedCleanupRetainedIdentityKeys
        val fingerprints = if (retained.isEmpty()) emptyList() else gallery()
            .filter { it.mediaIdentityKey() in retained }
            .mapNotNull { hash(it, file.salt) }
        val backup = file.copy(
            pins = pins.intersect(visibleNames()).map(file::albumHash).toSet(),
            kept = fingerprints.groupingBy { it }.eachCount().filterValues { it == 1 }.keys
        )
        val bytes = backup.encode()
        currentCoroutineContext().ensureActive()
        requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
        check(read(uri) == backup)
        val skipped = pins.size + retained.size - backup.pins.size - backup.kept.size
        return "已导出并校验。常用图集 " + backup.pins.size + " 个，长期保留 " +
            backup.kept.size + " 张，跳过 $skipped 项。"
    }

    fun read(uri: Uri): OrganizerBackup {
        require(DocumentsContract.isDocumentUri(context, uri))
        return requireNotNull(resolver.openInputStream(uri)).use { store.read(it) }
    }

    suspend fun match(file: OrganizerBackup): BackupMatches {
        val pins = visibleNames().filter { file.albumHash(it) in file.pins }.toSet()
        val photos = if (file.kept.isEmpty()) emptyMap() else {
            uniquePhotoMatches(file.kept, gallery()) { hash(it, file.salt) }
        }
        return BackupMatches(pins, photos)
    }

    suspend fun restore(file: OrganizerBackup, selection: BackupMatches) {
        // Re-query and re-hash the selected sizes. A recycled ID, new duplicate,
        // renamed album or revoked media grant invalidates the preview.
        require(selection.photos.keys.all { it in file.kept })
        val now = match(file.copy(kept = selection.photos.keys))
        check(now.pins.containsAll(selection.pins) && now.photos == selection.photos)
        currentCoroutineContext().ensureActive()
        store.restore(file, selection.pins, selection.photos.values.map { it.mediaIdentityKey() }.toSet())
    }
}
