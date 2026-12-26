package com.tabula.v3.data.repository

import android.content.Context
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.model.MediaItemKey
import com.tabula.v3.data.model.mediaItemKeyFromUri
import com.tabula.v3.data.preferences.RecommendMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors

/** One ordinary deck tail. Never stores actions, image bytes, paths or filenames. */
internal class DeckCheckpointStore(
    private val location: () -> File,
    private val now: () -> Long = System::currentTimeMillis
) {
    companion object {
        private const val FORMAT = 1
        private const val TTL = 7L * 24 * 60 * 60 * 1000
        private const val MAX_ROWS = 64 // Up to 50 cards plus outstanding decisions.
        private const val MAX_BYTES = 16 * 1024
        private const val HASH_BYTES = 32
        private val volumePattern = Regex("[A-Za-z0-9_-]{1,64}")
        private val io = Executors.newSingleThreadExecutor { task ->
            Thread(task, "DeckCheckpoint").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        private val writes = CoroutineScope(SupervisorJob() + io)
        private var instance: DeckCheckpointStore? = null

        @Synchronized
        fun get(context: Context): DeckCheckpointStore {
            val app = context.applicationContext
            return instance ?: DeckCheckpointStore({ File(app.noBackupFilesDir, "deck-tail.bin") })
                .also { instance = it }
        }
    }

    @Volatile private var revision = 0L
    private var writeFailed = false // Accessed only on the shared FIFO worker.

    /** Capture the list before returning. All file access, including directory lookup, is queued. */
    @Synchronized
    fun save(mode: RecommendMode, remaining: List<ImageFile>) {
        val rows = if (remaining.size <= MAX_ROWS) remaining.toList() else emptyList()
        val at = now()
        revision++
        writes.launch {
            writeFailed = true
            try {
                val file = location()
                val entries = rows.groupBy { it.mediaIdentityKey() }.values.mapNotNull {
                    it.singleOrNull()?.let(::entry)
                }
                if (entries.isEmpty()) {
                    Files.deleteIfExists(file.toPath())
                    File(file.path + ".new").delete()
                } else {
                    replace(file, encode(mode, at, entries))
                }
                writeFailed = false
            } catch (_: IOException) {
                // A failed clear/replace must not revive the preceding tail.
                discard()
            } catch (_: SecurityException) {
                discard()
            }
        }
    }

    private fun discard() {
        try {
            location().delete()
        } catch (_: IOException) {
            // The in-memory failure flag still prevents reuse.
        } catch (_: SecurityException) {
            // The in-memory failure flag still prevents reuse.
        }
    }

    /** Read only the caller's current eligible rows. A later save invalidates an in-flight read. */
    suspend fun restore(mode: RecommendMode, eligible: List<ImageFile>): List<ImageFile> {
        if (eligible.isEmpty()) return emptyList()
        val requested = synchronized(this) { revision }
        val result: List<ImageFile> = withContext(io) {
            if (writeFailed || revision != requested) return@withContext emptyList()
            val saved = try {
                read(location(), mode)
            } catch (_: IOException) {
                return@withContext emptyList()
            } catch (_: SecurityException) {
                return@withContext emptyList()
            }
            if (saved.isEmpty()) return@withContext emptyList()
            val ids = saved.mapTo(hashSetOf()) { it.key.id }
            val candidates = eligible.asSequence().filter { it.id in ids }
                .groupBy { MediaItemKey(it.volumeName.orEmpty(), it.id) }
            saved.mapNotNull { old ->
                val fresh = candidates[old.key]?.singleOrNull() ?: return@mapNotNull null
                val verified = entry(fresh) ?: return@mapNotNull null
                fresh.takeIf { verified.version.contentEquals(old.version) }
            }
        }
        return if (revision == requested) result else emptyList()
    }

    private class Entry(val key: MediaItemKey, val version: ByteArray)

    private fun entry(row: ImageFile): Entry? {
        val key = mediaItemKeyFromUri(row.uri) ?: return null
        val path = row.relativePath ?: return null
        if (row.uri.scheme != "content" || key.volumeName != row.volumeName || key.id != row.id ||
            !volumePattern.matches(key.volumeName) || key.volumeName.equals("internal", true) ||
            row.id <= 0 || row.dateAdded <= 0 || row.dateModified <= 0 || row.size <= 0 ||
            row.deletedAt != 0L || path.isBlank() || path.length > 4096 ||
            row.displayName.isBlank() || row.displayName == "unknown" || row.displayName.length > 1024
        ) return null
        val version = ByteArrayOutputStream()
        DataOutputStream(version).use {
            it.writeLong(row.dateAdded)
            it.writeLong(row.dateModified)
            it.writeLong(row.size)
            it.writeUTF(path)
            it.writeUTF(row.displayName)
        }
        return Entry(key, hash(version.toByteArray()))
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun encode(mode: RecommendMode, at: Long, rows: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeInt(FORMAT)
            data.writeLong(at)
            data.writeUTF(mode.name)
            data.writeInt(rows.size)
            for (row in rows) {
                data.writeUTF(row.key.volumeName)
                data.writeLong(row.key.id)
                data.write(row.version)
            }
        }
        val body = out.toByteArray()
        return body + hash(body)
    }

    private fun read(file: File, mode: RecommendMode): List<Entry> {
        // A killed writer may have left an uncommitted file. Never promote it on recovery.
        File(file.path + ".new").delete()
        val size = file.length()
        if (size <= HASH_BYTES || size > MAX_BYTES) return emptyList()
        val bytes = ByteArray(size.toInt())
        file.inputStream().buffered().let(::DataInputStream).use {
            it.readFully(bytes)
            if (it.read() != -1) return emptyList()
        }
        val body = bytes.copyOf(bytes.size - HASH_BYTES)
        if (!hash(body).contentEquals(bytes.copyOfRange(body.size, bytes.size))) return emptyList()
        val data = DataInputStream(body.inputStream())
        if (data.readInt() != FORMAT) return emptyList()
        val at = data.readLong()
        if (at <= 0 || now() - at !in 0L until TTL) {
            file.delete()
            return emptyList()
        }
        if (data.readUTF() != mode.name) return emptyList()
        val count = data.readInt()
        if (count !in 1..MAX_ROWS) return emptyList()
        val rows = List(count) {
            Entry(MediaItemKey(data.readUTF(), data.readLong()), ByteArray(HASH_BYTES).also { data.readFully(it) })
        }
        if (data.available() != 0 || rows.distinctBy { it.key }.size != count) return emptyList()
        return rows
    }

    private fun replace(file: File, bytes: ByteArray) {
        val pending = File(file.path + ".new")
        try {
            pending.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }
}
